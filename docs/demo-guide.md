# 10,000원 모의 결제와 장애 복구 시연

Windows x64의 개인 실습 PC, JDK 17, 비어 있는 8080 포트가 필요하다. Git으로 내려받은 프로젝트 루트에서 실행한다. 처음에는 Gradle과 의존성을 다운로드한다. Node.js 22.17.0은 JS 테스트에만 사용했다. 외부 키, Docker, PostgreSQL 서비스는 필요 없다.

실행 터미널의 [PaymentLog 출력](../README.md#콘솔에서-결제-흐름-추적하기)에서 `event=payment_committed`와 화면 이력을 대조한다. 정상 흐름은 5건, 응답 유실 후 복구는 8건이다. 새로고침하면 GET 요청의 `http_completed`가 추가되고 결제 상태 변경 건수는 그대로다.

## 1. 정상 결제와 중복 방지

```powershell
.\gradlew.bat demo --console=plain --args=normal
```

1. `Press Enter`가 나타나면 [로컬 화면](http://127.0.0.1:8080/)에서 **모의 결제** 표시를 확인한다. **테스트 주문 만들기**를 눌러 주문번호, 내부 ID가 있는 결과 주소와 이력 1건을 확인한다.
2. **10,000원 결제하기 → 인증 취소**를 선택한다. 실패 안내가 나타나도 결제 대기와 이력 1건이 유지된다.
3. 같은 주문에서 **인증하기**를 선택한다. 승인 후 주소에 id만 남고 결제 완료와 이력 3건이 보인다. 브라우저 새로고침 후 첫 화면으로 돌아가 **최근 주문 열기**를 누른다. APPROVED는 여전히 1건이다.
4. **전액 취소하기**에서 가상 사유를 입력하고 **10,000원 취소**를 누른다. 이력 5건, 마지막 상태 CANCELED, 취소 버튼 숨김을 확인한다. 새로고침해도 동일하다.
5. 터미널에서 Enter로 앱과 임시 DB를 종료한다. 다음 실행은 새 DB이므로 이전 결과 링크가 남아 있어도 주문을 새로 만든다.

## 2. 승인과 취소 응답을 모두 잃었을 때

```powershell
.\gradlew.bat demo --console=plain
```

같은 주소에서 새 주문을 만들어 인증한다. 아래 건수는 추가 조회 없이 순서대로 누른 경우다.

| 조작 | 화면과 마지막 이벤트 | 이력 |
|---|---|---:|
| 인증 성공 후 새로고침 | 승인 확인 중 · RESPONSE_LOST | 3 |
| PG 결과 다시 확인 → 최근 주문 재진입 | 결제 완료 · APPROVED | 4 |
| 전액 취소 후 새로고침 | 취소 확인 중 · RESPONSE_LOST | 6 |
| 90초 이후 새로고침 | 취소 확인 보류와 모의 원장 대조 안내 | 6 |
| PG 결과 다시 확인 | 원승인만 확인 · CANCEL_PENDING | 7 |
| PG 결과 다시 확인 → 새로고침 | 취소 완료 · CANCELED | 8 |

새로고침은 자체 DB만 읽는다. 수동 재조회는 PG 조회만 수행한다. 승인·취소 요청을 반복하는 실습은 [PowerShell 예제](../README.md#powershell로-응답-유실-시연)를 사용한다. 동시 승인 10건과 취소 2건의 실제 모의 PG 호출 횟수는 다음 테스트에서 검증한다. 데모 종료 후 실행한다.

```powershell
.\gradlew.bat test --tests '*PaymentRecoveryTest.tenSimultaneous*' --tests '*PaymentCancelTest.simultaneous*'
```

## 3. 오래 미확정인 주문을 조사할 때

- 결과 주소의 내부 ID로 `GET /api/payments/{id}`를 호출한다. 주문번호, 금액, 작업 종류, 마지막 작업 UUID, 결과 코드, traceId와 시간만 기록한다. 콜백 원문, 결제 키, 인증 헤더, 카드 정보는 복사하지 않는다.
- 모의 DB에서는 해당 작업의 요청 수와 결정을 아래처럼 읽는다. psql에서 주문번호를 입력하는 읽기 전용 예시다. 앱 재시작이 필요하면 [영속 테스트 DB](../README.md#기존-db로-앱-실행)를 사용한다.

```sql
\prompt 'Order ID: ' oid
SELECT p.status, p.operation, p.operation_id, a.status AS approval,
       a.amount, a.balance_amount, c.status AS cancellation, c.amount AS canceled_request,
       (SELECT count(*) FROM mock_pg.requests r
         WHERE r.operation_id = p.operation_id AND r.operation = p.operation) AS writes
FROM payment_mock.payments p
LEFT JOIN mock_pg.approvals a ON a.order_id = p.order_id AND a.payment_key = p.payment_key
LEFT JOIN mock_pg.cancellations c ON c.operation_id = p.operation_id AND c.payment_key = p.payment_key
WHERE p.order_id = :'oid';
```

- 토스 테스트라면 개발자센터 테스트 결제내역과 주문번호·승인액·취소액·잔액을 대조한다. 요청 제한이 풀리고 내역이 갱신된 뒤 수동 조회한다. 취소 사유의 UUID 표식, 전액 취소 성공, 잔액 0 중 하나라도 불명확하면 보류한다.
- 호출 직전 종료라면 쓰기 0건과 미발견도 가능하다. 미발견으로 실패를 확정하거나 원승인만 보고 재취소하지 않는다. 증거가 부족하면 보류 상태를 유지하고 담당자가 테스트 상점 내역을 다시 확인한다. SQL로 상태를 변경하지 않는다.
