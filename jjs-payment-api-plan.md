# jjs-payment-api 기획서

**v1.0 · 학습용 · 토스페이먼츠 테스트 환경 · 원화 카드 일시불**

## 1. 무엇을 만들 것인가

테스트 주문 한 건을 준비하고 카드 결제를 승인한 뒤, 저장된 결제 내역을 조회하고 전액 취소할 수 있는 가맹점 백엔드를 만든다. 가장 중요한 학습 목표는 **PG에서 이미 승인한 거래의 응답이 유실돼도 중복 승인 없이 자체 DB를 복구하는 것**이다.

첫 시연에서는 브라우저에서 ‘테스트 주문 만들기’를 누른다. 서버가 10,000원짜리 주문을 생성한다. 사용자가 결제창에서 인증을 마치면 서버가 승인 결과를 저장한다. 새로고침해도 같은 결제 한 건이 보이고, 전액 취소 후에는 취소 이력이 남아야 한다.

| 구분 | 범위 |
|---|---|
| 직접 구현 | 주문 정보 생성, 금액 검증, 승인·조회·전액 취소, 이력, 중복 방지, 불확실한 거래 재조회 |
| 최소 화면 | 주문 생성 및 결제 버튼, 인증 후 처리 화면, 실패 안내, 결과 조회 및 취소 버튼 |
| 외부에 위임 | 결제창, 카드 정보 입력과 인증, PG 거래 처리 |
| 후속 확장 | 웹훅, 주기적 거래 대사, 부분 취소, 다른 PG 연동 |
| 제외 | 상품·장바구니·배송·회원 관리, 자체 PG 및 카드사 구현, 실결제, 공개 배포 |

## 2. 시스템의 경계

Spring Boot 애플리케이션 하나가 REST API와 실습용 정적 HTML을 함께 제공한다. 브라우저에서 실행되는 HTML과 JavaScript가 프론트엔드다. 서버의 Controller는 백엔드 진입점이다. 같은 서버가 브라우저의 요청을 받고, PG에 대해서는 API 클라이언트로 동작한다.

```mermaid
flowchart TD
    U(["실습자"]) --> B["브라우저 · 실습 화면"]
    subgraph APP["jjs-payment-api · Spring Boot"]
        A["PaymentController"] --> S["PaymentService"]
        S --> R["PaymentRepository"]
        S --> T["TossPaymentClient"]
    end
    B -->|"자체 REST API"| A
    R --> DB[("PostgreSQL")]
    subgraph PG["토스페이먼츠 테스트 환경"]
        W[["결제창"]]
        P[["승인 · 조회 · 취소 API"]]
    end
    B -->|"SDK 호출"| W
    W -->|"인증 결과 리다이렉트"| B
    T -->|"서버 간 통신"| P
```

**구현 기본안**은 Java 17, Spring Boot, Gradle, PostgreSQL, Flyway, 정적 HTML과 JavaScript다. 기존 저장소가 있다면 호환되는 설정을 유지한다. 도메인 규칙은 서비스에서 관리하고, PG 전용 요청 형식과 오류 변환은 PaymentGateway 인터페이스의 구현체에 둔다.

## 3. 인증부터 승인까지

```mermaid
sequenceDiagram
    participant B as 브라우저
    participant S as 결제 서버
    participant D as DB
    participant P as 토스페이먼츠
    B->>S: 테스트 주문 생성
    S->>D: 주문번호와 확정 금액 저장
    S-->>B: 결제 ID, 주문번호, 주문명, 금액
    B->>P: 결제창 호출 및 사용자 인증
    P-->>B: 성공 URL로 이동
    B->>S: paymentKey, orderId, amount 전달
    S->>D: 주문 검증 및 승인 처리권 확보
    S->>P: 저장된 금액으로 승인 요청
    alt 승인 완료 및 응답 일치
        P-->>S: 승인 결과
        S->>D: 결제 완료 및 이력 저장
        S-->>B: 결제 완료
    else 응답 유실
        S->>D: 결과 확인 필요 기록
        S-->>B: 처리 중 안내
        S->>P: 거래 조회
        P-->>S: 거래 상태
        S->>D: 확인된 결과 반영
    end
```

성공 URL은 인증 결과가 도착한 지점이다. 화면은 백엔드가 승인 완료를 확인한 뒤에만 ‘결제 완료’를 표시한다. 실패 URL에 도착하면 사유를 안내한다. 브라우저가 보낸 실패 정보만으로 기존 승인 상태를 덮어쓰지 않는다.

## 4. 자체 REST API 초안

아래 경로는 직접 설계할 가맹점 API다. 외부 PG 경로와 구분한다. 실습은 로컬 단일 사용자 기준으로 진행한다.

| 메서드와 경로 | 입력 및 동작 | 정상 응답 |
|---|---|---|
| POST /api/payments | 본문 없이 테스트 주문 생성. 서버가 주문번호와 10,000원 확정 | 201, id·orderId·orderName·amount·status |
| POST /api/payments/confirm | paymentKey·orderId·amount 검증 후 승인 | 200, 결제 결과 또는 202, 확인 중 |
| GET /api/payments/{id} | 내부 ID로 저장된 상태와 이력 조회 | 200, 결제 상세 |
| POST /api/payments/{id}/cancel | cancelReason을 받아 전액 취소 | 200, 취소 결과 또는 202, 확인 중 |
| POST /api/payments/{id}/reconcile | 미확정 거래를 PG에서 재조회해 로컬 상태 복구 | 200, 확인된 결과 또는 202, 미확정 |

승인 요청 예시는 다음과 같다. 실제 실습에서는 인증 후 받은 값을 사용한다.

```json
{
  "orderId": "ORDER_20261218_000001",
  "paymentKey": "EXAMPLE_ONLY",
  "amount": 10000
}
```

입력 오류와 금액 불일치는 400, 없는 주문은 404, 상태 충돌은 409로 응답한다. 오류 본문에 code, message, traceId를 넣는다. 202 응답에는 내부 결제 ID와 조회 경로를 포함한다. 실습 화면은 상태를 조회하고 필요하면 ‘PG 결과 다시 확인’ 버튼을 제공한다.

## 5. 데이터와 상태 규칙

한 주문에 결제 시도 한 건만 허용한다. 최종 거절 후 새로 시도하려면 새 테스트 주문을 만든다. 미확정 상태에서는 기존 거래부터 확인한다.

| 테이블 | 주요 컬럼 및 제약 |
|---|---|
| payments | id UUID PK, order_id UNIQUE, order_name, amount BIGINT 양수, payment_key NULL 허용 UNIQUE, status, version, created_at, updated_at |
| payment_events | id PK, payment_id FK, operation, previous_status, next_status, result_code, trace_id, created_at |

내부 id, 상점 주문번호 orderId, PG 식별자 paymentKey를 구분한다. PG 식별자는 분해하지 않고 저장한다. 상태와 이력은 같은 DB 트랜잭션에서 변경한다.

| 내부 상태 | 진입 조건 | 다음 행동 |
|---|---|---|
| READY | 주문 생성 | 인증 후 승인 요청 가능 |
| CONFIRMING | 승인 처리권 확보 | 승인 결과 대기 |
| PAID | 승인 결과 검증 완료 | 전액 취소 가능 |
| FAILED | 최종 승인 거절 확인 | 종료 |
| CANCELING | 취소 처리권 확보 | 성공 시 CANCELED, 취소 거절로 원승인 유지 확인 시 PAID |
| CANCELED | 전액 취소 확인 | 종료 |
| UNKNOWN | 승인 또는 취소 결과 불명 | 이력에서 작업 종류를 확인하고 PG 조회로 복구 |

**중복 요청 처리** — 조건부 UPDATE로 READY → CONFIRMING 또는 PAID → CANCELING 전환에 성공한 요청만 외부 호출을 수행한다. 승인 전 paymentKey를 저장한다. 동일한 완료 요청은 기존 결과를 반환하고, 진행 중인 동일 요청은 202로 응답한다. 식별자나 금액이 다르면 거부한다.

**장애 복구** — 처리 시작을 먼저 커밋하고 외부 호출을 수행한 뒤 별도 트랜잭션으로 결과를 저장한다. 네트워크 대기 중 DB 잠금을 유지하지 않는다. 응답이 유실되면 UNKNOWN으로 기록한다. DB 장애로 기록조차 못 했다면 오래된 CONFIRMING과 CANCELING도 재조회 대상으로 삼는다. PG의 주문번호·결제 키·총액·상태를 대조하고, 결과가 불명확하면 재승인이나 재취소를 보류한다. 늦게 도착한 응답은 버전과 현재 상태를 확인해 반영한다.

## 6. 구현 순서와 완료 기준

| 단계 | 결과물 | 통과 조건 |
|---|---|---|
| 1. 로컬 흐름 | DB 마이그레이션, 자체 API, 모의 PG | 외부 키 없이 생성 → 승인 → 조회 → 취소 자동 테스트 통과 |
| 2. 테스트 PG 연동 | 테스트 키 설정, 결제창, 승인·조회·취소 연동 | 인증 성공과 승인 완료를 구분하고 실제 테스트 거래 결과를 대조 |
| 3. 장애 대응 | 동시 요청 제어, 이력, 재조회 | 아래 장애 시나리오를 자동 테스트로 재현 |
| 4. 재현 문서 | README, 구성도, API 예시, 검증 기록 | 새 DB에서 실행 절차 재현 가능. 미검증 항목 명시 |

### 필수 검증 시나리오

- [ ] 10,000원 주문에 100원으로 승인 요청하면 PG 호출이 0회다.
- [ ] 없는 주문이나 다른 paymentKey로 기존 승인 결과를 변경할 수 없다.
- [ ] 승인 요청 10개를 동시에 보내도 모의 PG 승인 호출은 1회다.
- [ ] 인증 후 페이지를 새로고침해도 승인 이력이 중복되지 않는다.
- [ ] PG가 승인한 뒤 응답을 끊으면 조회만으로 PAID를 복구한다.
- [ ] 승인 후 DB 저장에 실패하고 서버를 재시작해도 기존 거래를 찾는다.
- [ ] 전액 취소를 두 번 요청해도 모의 PG 취소 호출은 1회다.
- [ ] 취소 결과가 불명확하면 재조회 후 실제 취소 여부를 반영한다.

## 7. 실행 범위와 공식 자료

기본 프로필은 mock으로 두고 toss-test에서만 외부 테스트 API를 호출한다. 로컬 전용으로 실행하며 테스트용 기능을 외부에 공개하지 않는다. 시크릿 키는 서버 환경변수로 주입한다. 키, 인증 헤더, 카드 정보, 리다이렉트 쿼리 전체를 로그에 남기지 않는다. 공개 배포 전에는 사용자 인증과 거래별 접근 권한, 운영 설정, 모니터링을 별도로 검토해야 한다.

테스트 승인은 가상 거래다. 테스트 결과로 실제 출금·정산이나 운영 가용성을 보장할 수 없다. 자동 테스트와 브라우저 테스트의 결과를 분리해 기록한다.

- [토스페이먼츠 결제창형 연동 가이드](https://docs.tosspayments.com/guides/v2/payment-widget/integration-window)
- [코어 API 레퍼런스](https://docs.tosspayments.com/reference)
- [테스트 환경과 라이브 환경의 차이](https://docs.tosspayments.com/guides/v2/get-started/environment)
- [보안 및 금액 검증](https://docs.tosspayments.com/reference/using-api/security-trust)

