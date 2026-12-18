# JJS Payment API

로컬 1인 실습용 Spring Boot 애플리케이션. 모의 PG에서 주문 생성, 승인, 상세 조회, 전액 취소, 미확정 거래 재조회를 지원한다. 승인과 취소 모두 응답 유실과 앱 재시작 후 조회 복구를 검증했다. 토스 API와 브라우저 결제창은 아직 연결하지 않았다.

[기획서](jjs-payment-api-plan.md) · [검토안](jjs-payment-api-review.md) · [진행 기록과 다음 세션 프롬프트](docs/handoff.md)

## Windows에서 실행

JDK 17과 첫 빌드의 의존성 다운로드가 필요하다. Gradle Wrapper 9.5.1, Spring Boot 4.2.1, Flyway, PostgreSQL 17.12를 사용한다. Gradle 자체는 설치된 JDK 21에서도 시작할 수 있으며 빌드와 테스트에 Java 17 도구 체인을 사용한다. 검증 환경은 Windows x64다.

```powershell
.\gradlew.bat clean build
.\gradlew.bat demo
```

테스트와 데모는 Zonky가 로컬에 실행하는 임시 PostgreSQL을 사용한다. Docker, 시스템 서비스, 외부 결제 키가 필요 없다. 최초 실행 시 Maven Central에서 플랫폼용 DB 바이너리를 받는다. 임시 DB는 루프백 전용이며 로컬 연결을 신뢰하므로 개인 실습 PC에서 가상 데이터만 사용한다. 앱은 기본적으로 127.0.0.1의 8080 포트를 사용한다. **데모 종료는 첫 터미널에서 Enter**를 누른다. 강제 종료 시 DB 프로세스가 남을 수 있다. 데모를 다시 실행하면 새 DB가 생긴다.

### 응답 유실 시연

데모에 `Press Enter`가 표시되면 다른 PowerShell에서 실행한다. 매번 합성한 모의 식별자를 사용한다.

```powershell
$base = 'http://127.0.0.1:8080/api/payments'
$order = Invoke-RestMethod -Method Post -Uri $base
$order
$body = @{
    orderId = $order.orderId
    paymentKey = [guid]::NewGuid().ToString()
    amount = $order.amount
} | ConvertTo-Json
$confirm = @{ Method = 'Post'; Uri = "$base/confirm"; ContentType = 'application/json'; Body = $body }

Invoke-RestMethod @confirm
Invoke-RestMethod @confirm
Invoke-RestMethod -Method Post -Uri "$base/$($order.id)/reconcile"
Invoke-RestMethod @confirm
(Invoke-RestMethod -Uri "$base/$($order.id)").events |
    Format-Table operation, previousStatus, nextStatus, resultCode
```

주문 금액은 10,000원이다. 처음 두 승인은 202와 `UNKNOWN`, 재조회와 마지막 승인은 200과 `PAID`를 반환한다. 아래 네 건의 이력만 남는다.

| 작업 | 이전 | 다음 | 결과 |
|---|---|---|---|
| CREATE | — | READY | CREATED |
| CONFIRM | READY | CONFIRMING | CLAIMED |
| CONFIRM | CONFIRMING | UNKNOWN | RESPONSE_LOST |
| RECONCILE | UNKNOWN | PAID | APPROVED |

이어서 같은 주문을 전액 취소한다. 데모에서는 PG가 취소를 기록한 뒤 응답을 유실하고 첫 조회에는 원승인만 보여 준다.

```powershell
$path = "$base/$($order.id)"
$cancel = @{
    Method = 'Post'
    Uri = "$path/cancel"
    ContentType = 'application/json'
    Body = '{"cancelReason":"demo"}'
}
Invoke-RestMethod @cancel
Invoke-RestMethod -Method Post -Uri "$path/reconcile"
Invoke-RestMethod @cancel
Invoke-RestMethod -Method Post -Uri "$path/reconcile"
Invoke-RestMethod @cancel
(Invoke-RestMethod -Uri $path).events |
    Format-Table operation, previousStatus, nextStatus, resultCode, operationId
```

처음 세 응답은 202와 `UNKNOWN`, 마지막 두 응답은 200과 `CANCELED`다. 취소 요청 세 번 중 첫 요청만 PG에 전송된다. 아래 네 이벤트는 같은 취소 작업 ID를 공유한다.

| 작업 | 이전 | 다음 | 결과 |
|---|---|---|---|
| CANCEL | PAID | CANCELING | CLAIMED |
| CANCEL | CANCELING | UNKNOWN | RESPONSE_LOST |
| RECONCILE | UNKNOWN | UNKNOWN | CANCEL_PENDING |
| RECONCILE | UNKNOWN | CANCELED | CANCELED |

### 기존 DB로 앱 실행

앱 재시작 후에도 데이터를 유지하려면 전용 로컬 PostgreSQL DB를 준비하고 스키마 생성 권한을 부여한다. 환경변수 `JJS_DB_URL`, `JJS_DB_USER`, `JJS_DB_PASSWORD`를 터미널 외부에서 주입한다. 기본 URL은 `jdbc:postgresql://127.0.0.1:5432/jjs_payment_mock`이다. 테스트용 DB와 가상 식별자만 사용하고 인증 정보는 저장소에 넣지 않는다.

```powershell
# 정상 승인과 전액 취소
.\gradlew.bat bootRun

# 응답 유실을 재현할 때는 위 앱을 종료한 후 실행
.\gradlew.bat bootRun --args="--payments.mock.lose-confirm-response=true --payments.mock.lose-cancel-response=true"
```

같은 DB에서 재시작한 뒤 보관한 내부 ID로 상세 조회한다. 테스트 전용 의존성과 데모는 배포용 JAR에서 제외된다.

## 현재 API

| 메서드 | 경로 | 동작 |
|---|---|---|
| POST | `/api/payments` | 요청 본문 없이 주문 생성, 201 |
| POST | `/api/payments/confirm` | orderId, paymentKey, amount 입력. 승인 처리 또는 기존 결과 반환 |
| GET | `/api/payments/{id}` | 가맹점 DB의 현재 상태와 이벤트 조회, 200 |
| POST | `/api/payments/{id}/cancel` | `{"cancelReason":"주문 취소"}`만 허용. 전액 취소 확정 또는 최종 거절 시 200, 확인 중 202 |
| POST | `/api/payments/{id}/reconcile` | 기존 PG 거래 조회. 확정 시 200, 보류 시 202 |

응답의 `id`와 `lookupUrl`로 기존 주문을 찾는다. `operation`은 최초에 null이며 이후 마지막 작업인 `CONFIRM` 또는 `CANCEL`을 유지한다. `UNKNOWN`일 때 이 값으로 어떤 결과를 기다리는지 구분한다. 상세 조회의 `events`에는 작업, 작업 ID, 전후 상태, 결과 코드, 요청별 traceId와 시각이 있다. 결제 키와 취소 사유는 반환하지 않는다.

- 동일 키와 금액으로 승인 요청을 반복하면 현재 상태를 반환한다. 취소 중이거나 취소 완료된 주문도 마찬가지다. 진행 중인 작업과 미확정 작업에는 202를 반환하며 GET은 항상 조회 성공 시 200이다.
- 취소는 `PAID`에서만 시작한다. 사유는 공백만으로 구성할 수 없으며 최대 200자다. 금액 등 추가 필드는 400이다. 취소 진행 중에는 사유를 바꿔도 202, 취소 완료 후에는 200과 기존 결과를 돌려준다. 승인 미확정·거절·미승인 주문의 취소와 READY의 재조회는 409다.
- 오류 본문에는 `code`, `message`, `traceId`가 있다. 400은 `INVALID_REQUEST` 또는 `AMOUNT_MISMATCH`, 404는 `PAYMENT_NOT_FOUND`, 409는 `PAYMENT_CONFLICT`, 503은 `STORAGE_UNAVAILABLE`이다. 503 이후에는 기존 주문부터 조회한다.

## 처리 순서와 복구 한계

1. [PaymentService](src/main/java/dev/jjs/payment/PaymentService.java)가 주문과 입력을 확인한다. [PaymentStore](src/main/java/dev/jjs/payment/PaymentStore.java)가 조건부 UPDATE로 READY → CONFIRMING 또는 PAID → CANCELING 전환에 성공한 요청의 작업 ID, 시작 시각, 상태와 이력을 한 번에 커밋한다. 취소는 승인 키를 보존하고 새 작업 ID를 쓴다.
2. 가맹점 트랜잭션 밖에서 [PaymentGateway](src/main/java/dev/jjs/payment/PaymentGateway.java)를 호출한다. [모의 PG](src/main/java/dev/jjs/payment/MockPaymentGateway.java)는 `mock_pg.requests`에 호출을 개별 기록한다. 취소 시 `mock_pg.approvals`의 상태·잔액 변경과 `mock_pg.cancellations`의 작업별 결정·사유 저장을 한 SQL 문으로 커밋한다. 데모는 커밋 후 응답 유실 예외를 보낸다. 사유에는 가상 데이터만 쓴다.
3. 두 번째 가맹점 트랜잭션이 작업 ID·상태·버전을 비교한다. 일치할 때만 상태와 이력을 갱신한다. 경쟁에서 진 요청은 최신 상태를 읽는다. HTTP 요청별 traceId와 PG 작업 ID의 수명은 다르다.
4. `UNKNOWN`은 즉시, `CONFIRMING`과 `CANCELING`은 기본 90초 뒤 수동 재조회할 수 있다. 기한이 지나도 PG 쓰기를 반복하지 않는다. 조회 결과는 주문번호·결제 키·원금·KRW를 대조한 뒤 원래 작업별로 판정한다. 미발견·응답 누락·불일치는 미확정으로 둔다.

| 원래 작업 | 모의 PG에서 확인한 내용 | 결과 |
|---|---|---|
| 승인 | DONE | PAID |
| 승인 | ABORTED 또는 EXPIRED | FAILED. 재시도는 새 주문으로 진행 |
| 취소 | CANCELED, 잔액 0, 같은 작업의 전액 취소 DONE | CANCELED |
| 취소 | DONE, 원금 전액 유지, 같은 작업의 전액 취소 REJECTED | PAID와 CANCEL_REJECTED 이력. 이후 새 취소 요청만 새 작업 ID로 허용 |
| 취소 | DONE만 확인, 부분 취소, 잔액 또는 이력 불일치 | UNKNOWN 유지. 재취소 금지 |

두 유실 설정은 각각 켤 수 있다. 모의 취소 유실 시 첫 순차 조회에만 이전 승인 상태를 보여 주며, 이후 조회는 저장한 결정을 반환한다. 기본값은 둘 다 꺼져 있다. 확정 거절은 테스트에서 해당 모의 승인 행의 `reject_cancel`을 설정해 재현한다.

사용자가 돌아오지 않거나 처리권 확보 직후 PG 호출 전에 중단되면 미확정 주문이 계속 남을 수 있다. 자동 대사와 POST 재시도는 없다. 모의 PG는 가맹점과 같은 PostgreSQL의 별도 스키마에 있다. 앱 종료와 가맹점 저장 실패는 재현할 수 있지만 물리 DB 전체 장애, 실제 HTTP 단절과 토스 연동은 별도 검증 대상이다.

## 테스트

```powershell
.\gradlew.bat test --tests '*PaymentRecoveryTest' --rerun-tasks
.\gradlew.bat test --tests '*PaymentRestartTest' --rerun-tasks
.\gradlew.bat test --tests '*PaymentCancel*' --tests '*PaymentLateResponseTest' --rerun-tasks
```

각 테스트 클래스가 전용 PostgreSQL을 실행한다. HTTP 테스트는 패키징한 앱을 별도 JVM의 임의 로컬 포트에서 검증한다. 늦은 승인 응답은 같은 JVM에서 실제 서비스와 DB를 사용해 응답 전달 순서를 제어한다. 결과는 `build/reports/tests/test/index.html`과 `build/test-results/test/`에 생성된다. 테스트 중 제약 조건 위반 로그는 중복 키 및 이력 저장 장애를 주입한 결과다.
