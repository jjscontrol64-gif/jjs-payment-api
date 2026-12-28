# 결제 v1 프로젝트 등록부와 거래 소유권

2026-12-27 · [데이터 설계](../../jjs-platform-docs/architecture/payment-db-v1/README.md) · [인증](v1-security.md) · [주문 확인](../../jjs-platform-docs/contracts/order-verification-v1/README.md)

## 구현 전 인수 기준

| 사례 | 기대 결과 |
|---|---|
| 기본 mock 및 toss-test | 기존 스키마와 V1~V4 유지. v1 등록부·조회 핸들러 비활성 |
| 전용 DB에 최초 기동과 재기동 | payment_v1에 V5·V6·V7 각각 한 번, 기존 DB에 v1 테이블 0개. 다른 DB·계정·혼합 프로필은 전용 마이그레이션 전 거부 |
| 등록부 활성화 | 등록된 issuer·azp·용도·scope, worker 주체 일치 필수. 비활성화와 권한 회수 즉시 반영. DB 장애 시 503, 설정으로 폴백 금지 |
| 같은 고객과 ORDER-001을 GAME 10000원, SHOP 30000원에 등록 | 양쪽 생성 가능, 프로젝트 내 주문 중복과 전역 PG 주문번호 중복 거부. 회원·금액·상점 재귀속 거부 |
| 본인 결제 조회 | 현재 회원·주문 확인과 응답 대조 후 해당 거래만 200. 소유권과 무관한 내부 데이터 제외 |
| 다른 프로젝트·타인·미존재·재가입 | 같은 404. 소유 후보가 없으면 주문 확인 0회. 회원 정지는 403, 잘못된 확인 증거나 확인 불가는 503 |
| 원격 확인 중 프로젝트 정지 | 재검사 후 정보 반환 금지. 외부 호출 중 결제 DB 잠금 없음 |
| 이벤트 | 등록된 worker만 자기 프로젝트의 이벤트를 조회. 타 프로젝트는 404, 고객 권한은 403 |
| 부작용 | 읽기 계정으로 원장 변경 불가. 조회·거부 전후 거래·이력·이벤트 수 동일, 모의 PG 요청 0건 |

**결제 생성.** 아래 거부 사례에서는 결제·이력·명령·회원 연결이 늘지 않고 PG 요청도 0건이어야 한다.

| 사례 | 기대 결과 |
|---|---|
| 예약된 주문의 최초 생성 | 프로젝트에 CREATE로 확인한 뒤 201. 결제·이력·명령 각 1건, 결과 이벤트 0건 |
| 응답 유실 후 같은 키와 내용 | REPLAY로 현재 소유권을 확인한 뒤 200과 같은 paymentId. 추가 행 없음 |
| 같은 주문을 새 키로 요청 | 200과 같은 paymentId. 새 키의 명령만 1건 추가 |
| 등록된 주문의 금액·버전 변경, 키를 다른 주문에 재사용 | 409 IDEMPOTENCY_CONFLICT. 소유권이 없으면 충돌 여부를 알리지 않고 404 |
| 미등록 주문의 금액 또는 예약 버전 불일치 | 각각 400 AMOUNT_MISMATCH, 409 RESERVATION_CONFLICT |
| 타인·타 프로젝트·재가입·예약하지 않은 주문 | 404. 기존 주문의 존재 여부를 구분할 수 없음 |
| 회원 정지·탈퇴, 생성 권한 회수, 확인 불가 | 403, 403, 503. 확인 중 프로젝트나 클라이언트를 정지해도 저장하지 않음 |
| 동시 요청 10건 | 같은 키와 서로 다른 키 모두 201은 1건, 나머지는 200. 결제 1건 |
| 이력 저장 실패 | 결제·명령·회원 연결까지 모두 되돌리고 503. 같은 키로 다시 요청 가능 |

**결제 시도와 모의 승인.** 거부 사례에서는 시도 소비, 결제·이력·명령·결과 이벤트 변경과 PG 요청이 모두 0건이어야 한다. PG 요청 수는 승인과 조회를 나눠 센다.

| 사례 | 기대 결과 |
|---|---|
| READY 거래에 시도 발급 | ATTEMPT 확인 후 201. 원래 금액·PG 주문번호·만료 시각을 반환. 결제 상태와 버전은 그대로 |
| 시도 재발급 | 이전 미사용 시도는 무효. 미사용 시도는 언제나 최대 1개. 이전 시도로 승인하면 409 ATTEMPT_CONFLICT |
| 정상 승인 | CONFIRM 확인 후 시도 소비·처리권·이력을 함께 커밋하고 PG 승인 1회. 200 PAID, 이력 3건(생성·선점·확정), 결과 이벤트 1건 |
| 같은 키로 동시 승인 10건 | PG 승인 1회, 확정 이력과 결과 이벤트 각 1건. 응답은 확정 200 또는 처리 중 202 |
| 서로 다른 키로 동시 승인 10건 | 한 요청만 처리권 확보. 나머지는 409, PG 승인 1회 |
| 같은 키의 내용 변경(금액 포함), 다른 결제에 키 재사용 | 소유권 확인 후 409 IDEMPOTENCY_CONFLICT |
| 새 요청의 금액 불일치 | 400 AMOUNT_MISMATCH. 시도는 미사용 상태로 유지 |
| 만료·교체·다른 결제의 시도, 다른 PG 주문번호 | 409 ATTEMPT_CONFLICT |
| 다른 결제에 이미 쓴 결제 키 | 409 STATE_CONFLICT |
| 타인·타 프로젝트·재가입, 회원 비활성, 확인 불가, 확인 중 등록 정지 | 404, 403, 503, 404 |
| PG 확정 거절 | 200 FAILED와 CONFIRM_REJECTED, 거절 이벤트 1건. 재승인 불가 |
| PG 응답 유실·오류·주문번호나 금액이 다른 응답 | 202 UNKNOWN, 결과 이벤트 0건. 같은 키의 재요청은 PG를 다시 부르지 않음 |
| UNKNOWN 또는 기한이 지난 처리 중 거래의 재조회 | PG 조회만 1회. 확정되면 200과 이벤트 1건, 미확정이면 202 유지. PG 승인 횟수는 늘지 않음 |
| 처리 기한 전, READY 또는 확정된 거래의 재조회 | 409 STATE_CONFLICT, PG 요청 0건 |
| 늦게 도착한 응답과 재조회의 경합 | 같은 작업의 확정 1회. 늦은 미확정 응답이 확정 결과를 덮지 않음 |
| PG 응답 대기 중 등록 정지 | 결과와 이벤트는 저장하고 고객에게는 404 |
| 처리권 저장 실패, 확정 저장 실패 | 처리권 실패는 전부 되돌리고 PG 0회. 확정 실패는 처리 중으로 남고 기한 후 조회로 복구 |
| 저장된 결제 키 | 원문 없음. 별도 키로 암호화하며 다른 거래로 옮긴 암호문은 열 수 없음 |

## 실행 경계

기본값은 비활성이다. 기존 [mock과 toss-test 설정](../README.md#기존-db로-앱-실행), V1·V3 공통 경로, V2·V4 mock 경로 및 기존 이력을 보존한다. v1은 명시적으로 활성화한 로컬 단일 mock 앱에만 연결한다. 기존 mock API와 v1은 각각 다른 DB와 계정으로 실행한다. 기존 거래에 프로젝트나 회원을 추정해 넣지 않는다.

[기동 검사](../src/main/java/dev/jjs/payment/v1/V1Database.java)는 별도 DataSource로 전용 DB와 로그인 계정을 확인한다. 전용 [V5](../src/main/resources/db/payment-v1/V5__project_registry_and_owned_payments.sql)는 payment_v1 스키마와 그 안의 독립 flyway_schema_history를 사용한다. 신규 이력의 첫 버전은 5다. 기존 DB에서 4 다음에 실행하는 방식은 지원하지 않는다. [Flyway 탐색 경로](https://documentation.red-gate.com/flyway/reference/configuration/flyway-locations-setting)와 [PostgreSQL 스키마](https://www.postgresql.org/docs/17/ddl-schemas.html)를 참고한다.

- 전용 빈 DB 이름은 jjs_payment_v1이다. 소유자 jjs_v1_owner, 조회자 jjs_v1_reader, 생성자 jjs_v1_creator, 승인자 jjs_v1_approver를 분리한다. V6와 V7이 생성자와 승인자에게 권한을 부여하므로 **네 계정 모두 마이그레이션 전에 만들어야 한다**. 생성이나 승인 기능을 끄더라도 같다. 사용하는 계정은 로그인 가능해야 하고 슈퍼유저·역할 생성·DB 생성·복제·RLS 우회 권한을 부여하지 않는다. 조회자·생성자·승인자에게 소유자 또는 전체 데이터 읽기·쓰기 역할을 상속하지 않는다.
- V5는 프로젝트·클라이언트·scope·상점·회원 연결과 거래를 만들고, 거래와 현재 작업의 상호 참조에 필요한 명령·시도·이력·결과 대기까지 함께 생성한다. 조회 계정에는 스키마 사용과 조회에 필요한 테이블·열의 SELECT만 부여한다. 결제 키, 멱등 검증값, 원본 이력은 조회할 수 없다. [PostgreSQL 권한](https://www.postgresql.org/docs/17/ddl-priv.html)
- 이미 공개한 V5는 수정하지 않고 [V6](../src/main/resources/db/payment-v1/V6__payment_creation_access.sql)에서 생성자 권한만 추가한다. 생성자는 회원 연결·READY 결제·명령·이력을 추가할 수 있다. 수정과 삭제, PG 키 열, 결제 시도 연결, 결과 이벤트 추가 권한은 없다. 따라서 이 계정만으로 승인이나 취소 처리권을 얻을 수 없다.
- [V7](../src/main/resources/db/payment-v1/V7__payment_approval_access.sql)은 암호화한 결제 키 테이블과 승인자 권한을 추가한다. 승인자는 시도 발급·소비, 승인 명령, 상태·이력·결과 이벤트 저장만 할 수 있다. 결제를 새로 만들거나 금액·소유자·상점·등록부를 바꿀 수 없다. 등록 행의 잠금에는 수정 권한이 필요하므로 소유자 권한으로 실행되는 hold_access 함수로만 잠근다.
- 운영용 프로필과 등록 관리 API는 없다. 마이그레이션은 프로젝트, 계정, 거래 데이터를 자동으로 넣지 않는다. [가상 등록부](../src/test/resources/v1-registry.sql)와 [가상 거래](../src/test/resources/v1-ownership.sql)는 테스트 전용이다. 운영 이전에는 마이그레이션을 앱과 분리하고 별도 권한·감사·비밀 관리 및 회수 절차를 검토한다.

## 로컬 설정과 등록

아래 항목은 저장소 밖 설정 또는 테스트 프로세스에서만 제공한다. 로컬 DB가 없는 경우 아래 자동 시험으로 재현할 수 있다.

| 설정 | 값 또는 조건 |
|---|---|
| payments.v1.database.enabled | true일 때 전용 DB와 두 조회 핸들러를 사용한다 |
| payments.v1.database.url | jdbc:postgresql://127.0.0.1:포트/jjs_payment_v1 |
| payments.v1.database.owner-password, reader-password | 각각 전용 소유자와 조회자 비밀값. 두 항목 모두 payments.v1.database 아래에 둔다 |
| payments.v1.creation.enabled | 기본 false. true일 때만 POST /v1/payments를 연다. 전용 DB 모드가 필요하다 |
| payments.v1.database.creator-password | 생성 기능을 켤 때 필수인 생성자 비밀값 |
| payments.v1.creation.digest-secret | 32바이트 난수의 Base64. 멱등 키와 요청 내용을 HMAC으로 저장하는 데 쓴다. 바꾸면 기존 키를 알아볼 수 없으므로 현재는 교체를 지원하지 않는다 |
| payments.v1.approval.enabled | 기본 false. true일 때만 시도·승인·재조회 경로 세 개를 연다. 전용 DB 모드가 필요하다 |
| payments.v1.database.approver-password | 승인 기능을 켤 때 필수인 승인자 비밀값 |
| payments.v1.approval.digest-secret, key-secret | 각각 32바이트 난수의 Base64이며 서로 달라야 한다. 앞의 값은 시도·멱등 키·요청 내용의 HMAC, 뒤의 값은 결제 키의 AES-GCM 암호화에 쓴다. 교체는 아직 지원하지 않는다. key-secret을 잃으면 미확정 승인을 조회할 수 없다 |
| payments.v1.approval.attempt-ttl | 시도 유효 시간. 기본 10분은 로컬 시험을 위해 정한 값이며 계약 검토에서 확정한다 |
| payments.stale-after | 처리 중 거래를 재조회할 수 있을 때까지의 시간. 기존 앱과 같은 값을 쓴다 |
| payments.v1.security.enabled, issuer, secret | [인증 설정](v1-security.md#인증-설정). DB 모드에서는 정적 clients 매핑을 함께 설정할 수 없다 |
| payments.v1.orders.[프로젝트 ID] | url, client, audience, credential-ref, secret을 프로젝트별로 지정한다. 등록부와 동일한 대소문자를 사용한다. 비밀값은 DB에 저장하지 않는다 |

1. projects에 소유 조직과 HTTPS 확인·복귀·수신 주소를 비활성으로 등록한다. clients의 (issuer, azp)는 전체에서 유일하다. 고객은 CUSTOMER와 payments:read, 결제를 만들려면 payments:create, 시도 발급과 승인에는 payments:confirm, 재조회에는 payments:reconcile도 필요하다. 이벤트 복구에는 WORKER와 payment-events:read 및 정확한 worker_subject가 필요하다. 두 용도의 audience는 payment-api다.
2. 주문 확인용 ORDER_CHECK는 해당 프로젝트에서 하나만 활성화한다. 별도 대상, orders:verify, credential_ref를 사용한다. 신규용 상점은 한 개만 지정하고 과거 결제의 상점과 소유자는 고정한다. 회원 재가입은 새 member_ref를 사용한다. 프로젝트 등록 변경 시 revision을 올린다.
3. [인증 필터](../src/main/java/dev/jjs/payment/security/PaymentAuthentication.java)는 서명과 온라인 상태를 확인한 뒤 [등록부](../src/main/java/dev/jjs/payment/v1/V1Store.java)에서 활성 프로젝트·클라이언트·용도·scope를 요청마다 조회한다. 미등록·회수 시 403, DB 확인 실패 시 503이다. 정적 매핑을 재사용하지 않는다.
4. [고객 조회](../src/main/java/dev/jjs/payment/v1/V1Reads.java)는 project_id, issuer, subject, payment_id가 일치하는 거래를 찾은 뒤 해당 member_ref와 원거래 값으로 [주문 확인](../src/main/java/dev/jjs/payment/v1/OrderReadVerifier.java)을 요청한다. DB와 설정의 호출 계정·대상·주소·비밀 참조가 일치해야 한다. 고객 토큰을 전달하지 않는다. 고정 발급자의 전용 Client Credentials로 READ만 요청한다. 응답의 상관 ID·작업·주문·결제·버전·금액·통화를 대조하고 DB 권한과 거래를 다시 읽는다. 허용 동작 목록 allowedActions는 비워 둔다. 회원·주문 상태까지 반영한 목록은 취소 구현 때 정하며, 그전까지 프로젝트는 이 값으로 버튼을 결정하지 않는다.
5. 이벤트는 프로젝트와 worker 주체·권한을 대조해 해당 프로젝트의 eventId 하나만 반환한다. 고객·다른 프로젝트에 원장을 노출하지 않는다. 두 GET 모두 PG를 호출하지 않는다.
6. [결제 생성](../src/main/java/dev/jjs/payment/v1/V1Creation.java)은 기존 거래 확인, 프로젝트 주문 확인, 저장 순으로 진행한다. 프로젝트 응답을 기다리는 동안 DB 연결을 잡지 않는다. [저장](../src/main/java/dev/jjs/payment/v1/CreationStore.java) 직전에 등록부와 거래를 다시 읽어 확인 전과 같을 때만 회원 연결·결제·명령·이력을 한 트랜잭션으로 커밋한다. 경합에서 지면 권한 확인부터 다시 시작하며 최대 3회 시도한다. PG는 호출하지 않는다.
7. [시도와 승인](../src/main/java/dev/jjs/payment/v1/V1Approval.java)은 프로젝트에 ATTEMPT 또는 CONFIRM으로 확인한 뒤 [저장소](../src/main/java/dev/jjs/payment/v1/ApprovalStore.java)에서 등록 행과 결제 행을 잠그고 확인 전 내용과 다시 대조한다. 시도 소비, 승인 명령, 암호화한 결제 키, CONFIRMING 상태와 이력을 함께 커밋한다. **그다음 잠금 없이 모의 PG에 승인을 한 번만 요청한다.** 처리권 저장까지는 다시 시도할 수 있지만 PG 요청은 재시도 범위 밖이다. 현재는 상점의 provider가 MOCK일 때만 진행한다.
8. PG 결과는 처리권을 얻은 명령 ID로 저장한다. 확정이면 상태·이력·결과 이벤트를 함께 커밋한다. 응답이 없거나 주문번호·결제 키·금액이 다르면 UNKNOWN으로 두고 202와 Retry-After를 반환한다. 재조회는 저장한 결제 키로 PG 조회만 수행한다. 결과를 저장한 뒤 고객 권한이 사라졌다면 응답은 404지만 저장한 결과와 이벤트는 유지한다.

루프백 HTTP 발급자는 임시 Keycloak 인증 시험용이다. 주문 확인 계약은 customerIssuer와 주문 서버 모두 HTTPS를 요구한다. 로컬 HTTP 발급자, 누락된 전용 설정, 인증 장애 또는 불일치한 주문 확인 응답으로 고객 거래를 반환하지 않는다. [GAME·SHOP 통합 시험](../../jjs-platform-samples/README.md#검증)은 별도 HTTPS 발급자와 [결제 서버 준비 코드](../verification/sample_fixture.py)를 사용한다. 등록부만 넣고 결제 0건에서 시작해 두 샘플의 주문을 실제로 등록한다.

## 검증 및 복구

결제 저장소 루트에서 실행한다. 마지막 명령은 [로컬 인증 도구](../../jjs-auth-server/README.md)와 비어 있는 18080·15432·18086 포트가 필요하다. 전용 DB는 매번 임시 클러스터에서 생성하고 종료한다.

```powershell
.\gradlew.bat clean build
node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs
..\jjs-auth-server\.venv\Scripts\python.exe -B -u .\verification\keycloak_reads.py --database
```

[재기동 시험](../src/test/java/dev/jjs/payment/V1DatabaseTest.java)은 V5·V6·V7 단일 적용과 Swagger 노출 경계를 확인한다. [생성 시험](../src/test/java/dev/jjs/payment/v1/V1CreationTest.java)은 실제 PostgreSQL에서 중복·경합·롤백·계정 권한을 확인한다. [승인 시험](../src/test/java/dev/jjs/payment/v1/V1ApprovalTest.java)은 호출 횟수를 세는 PG 대역으로 위 승인 기준을 검사한다. [소유권 시험](../src/test/java/dev/jjs/payment/v1/V1AccessTest.java)은 실제 PostgreSQL과 주문 확인 HTTP 대역을 사용한다. [Keycloak 시험](../verification/keycloak_reads.py)은 실행 JAR과 임시 realm을 연결한다.

문제가 생기면 신규 요청을 중단하고 전용 DB 설정을 끈 뒤 정적 인증 설정도 비활성화하여 재기동한다. 생성만 멈추려면 payments.v1.creation.enabled를 끈다. 기존 조회는 유지된다. payments.v1.approval.enabled를 끄면 새 승인과 함께 **미확정 승인의 재조회도 멈춘다**. 끄기 전에 CONFIRMING과 UNKNOWN 거래를 먼저 확인한다. 처리권 커밋과 PG 요청 사이에 앱이 종료되면 PG에 거래가 없어 조회로 확정되지 않는다. 자동으로 다시 승인하지 않으며 운영자 해소 절차는 아직 없다. V5~V7 이력·소유권·거래는 보존한다. 기존 /api로 자동 우회하거나 Flyway clean 또는 임의 소유권 변경으로 복구하지 않는다.

## 2026-12-27 검증 기록

- 구현 전 정적 클라이언트 목록 없이 기동하면 인증 구성 오류가 발생했다. 첫 V5 시험에서 발급자 정규식의 SQL 구문 오류를 발견해 수정했다. 최종 시험에서 앱을 두 번 기동해 V5 성공 기록 1건과 기존 mock DB의 payment_v1 스키마 0개를 확인했다. 잘못된 DB·프로필 조합, 정적 매핑 혼용, 조회자의 소유자 권한 상속은 전용 마이그레이션 전에 거부했다.
- 전용 DB와 Swagger UI를 함께 켜도 명세에는 기존 /api 6개만 있었다. Git 기준 e7df5af와 V1~V4가 일치했다. 배포 JAR에 V5가 포함됐고 가상 등록·주문 데이터는 제외됐다.
- 같은 주체·주문번호의 GAME 10000원과 SHOP 30000원을 구분했다. 주문 확인 대역으로 정상 소유자의 200, 타인·타 프로젝트·재가입 404, 회원 정지 403, 금액 증거 오류 503과 확인 도중 등록 정지를 검증했다. DB 읽기 계정은 결제 변경과 PG 키 열 조회 권한이 없었다.
- 임시 Keycloak과 실행 JAR에서 동일한 토큰으로 프로젝트·클라이언트·scope 회수 후 각각 403을 확인했다. GAME 이벤트는 GAME worker 200, SHOP worker 404였다. DB 권한을 거두면 503, 복원하면 다시 200이었다. 주문 확인을 연결하지 않은 본인 거래는 503이었다. 가상 거래 2건·이력 4건·명령 3건·결과 대기 1건은 그대로였고 mock PG 요청 0건을 확인했다.
- 오프라인 clean build 4분 25초, Java 67건·JavaScript 8건 통과. 실패·오류·건너뜀 0건이다. 실서비스 주문 서버와 HTTPS 인증, 부하·복구 훈련, 결제 쓰기, 실제 PG 호출, 운영 DB 적용과 독립 검토는 범위 밖이다.

## 2026-12-27 결제 생성 검증 기록

- 구현 도중의 첫 전체 빌드에서 PaymentBearerTest 1건이 실패했다. Registration에 생성자가 두 개가 되어 정적 클라이언트 설정이 비어 있는 것으로 처리됐다. 조회만 허용하는 생성자에 바인딩을 지정해 고쳤고 시험의 입력과 기대값은 바꾸지 않았다.
- 실제 PostgreSQL에서 생성 시험 12건을 통과했다. 주문 확인 응답만 대역이다. 동시 요청 10건은 같은 키와 서로 다른 키 모두 결제 1건이었다. 이력 권한을 일부러 거두면 503과 함께 네 테이블 모두 0건이었고, 복구 후 같은 키로 201이었다.
- 오프라인 clean build 5분 13초, Java 79건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. JAR에 V5·V6가 포함되고 가상 등록부와 거래는 제외됐다.
- 임시 Keycloak으로 조회 회귀를 정적 설정과 DB 모드에서 각각 통과했다. [GAME·SHOP 통합 시험](../../jjs-platform-samples/acceptance.md)은 결제 0건에서 시작해 6건을 등록했고 PG 요청과 결과 이벤트는 0건이었다.
- 호출 빈도 제한 429, 멱등 기록 보관 기간과 만료, digest-secret 교체, 부하, 결제 시도·승인·취소, 독립 검토는 남아 있다.

## 2026-12-28 시도와 모의 승인 검증 기록

- 실제 PostgreSQL에서 승인 시험 23건을 통과했다. 주문 확인과 PG 응답은 대역이며 PG 대역은 승인과 조회 횟수를 따로 센다. 동시 승인 10건은 같은 키와 서로 다른 키 모두 PG 승인 1회, 결과 이벤트 1건이었다.
- 유실·오류·빈 응답과 주문번호·금액·잔액이 다른 응답, 처리 중 상태의 일곱 가지 모두 UNKNOWN으로 남았고 PG 승인을 다시 요청하지 않았다. 미발견 조회 뒤에도 UNKNOWN을 유지했고 다음 조회에서 이벤트 1건으로 확정했다.
- 처리권 저장 권한을 거두면 PG 요청 0건으로 모두 되돌아갔다. PG 승인 후 결과 이벤트 저장을 막으면 CONFIRMING으로 남았고 기한 후 조회 1회로 복구했다.
- 별도 사본의 소스에 결함 13개를 하나씩 넣어 시험의 검출력을 확인했다. 처음에는 9개만 검출했다. 확인 전후 대조 누락, 늦은 미확정 응답의 중복 기록, 암호문과 거래의 결합 누락을 잡는 시험을 추가해 12개를 검출했다. 나머지 하나는 hold_access의 반환값을 무시하는 변형이다. 바로 뒤의 거래 재조회가 같은 조건을 다시 검사하므로 결과가 달라지지 않는다. 등록 행이 실제로 잠기는지는 별도 시험으로 확인했다.
- 오프라인 clean build 6분 28초, Java 102건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. 임시 Keycloak으로 조회 회귀를 정적 설정과 DB 모드에서 각각 통과했다.
- [GAME·SHOP 통합 시험](../../jjs-platform-samples/acceptance.md)에서 모의 PG 승인 3회, 조회 1회, 결과 이벤트 3건을 확인했다. 그중 한 건은 결제 서버를 재시작한 뒤 조회로 복구했다.
- 취소, 이벤트 전달, 호출 빈도 제한 429, 비밀값 교체와 보관소, 처리권 커밋 직후 종료된 거래의 운영자 해소, 실제 PG 연결, 부하와 독립 검토는 남아 있다.
