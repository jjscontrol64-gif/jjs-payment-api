# 결제 v1 프로젝트 등록부와 거래 소유권

2026-12-27 · [데이터 설계](../../jjs-platform-docs/architecture/payment-db-v1/README.md) · [인증](v1-security.md) · [주문 확인](../../jjs-platform-docs/contracts/order-verification-v1/README.md)

## 구현 전 인수 기준

| 사례 | 기대 결과 |
|---|---|
| 기본 mock 및 toss-test | 기존 스키마와 V1~V4 유지. v1 등록부·조회 핸들러 비활성 |
| 전용 DB에 최초 기동과 재기동 | payment_v1에 V5 한 번, 기존 DB에 v1 테이블 0개. 다른 DB·계정·혼합 프로필은 전용 마이그레이션 전 거부 |
| 등록부 활성화 | 등록된 issuer·azp·용도·scope, worker 주체 일치 필수. 비활성화와 권한 회수 즉시 반영. DB 장애 시 503, 설정으로 폴백 금지 |
| 같은 고객과 ORDER-001을 GAME 10000원, SHOP 30000원에 등록 | 양쪽 생성 가능, 프로젝트 내 주문 중복과 전역 PG 주문번호 중복 거부. 회원·금액·상점 재귀속 거부 |
| 본인 결제 조회 | 현재 회원·주문 확인과 응답 대조 후 해당 거래만 200. 소유권과 무관한 내부 데이터 제외 |
| 다른 프로젝트·타인·미존재·재가입 | 같은 404. 소유 후보가 없으면 주문 확인 0회. 회원 정지는 403, 잘못된 확인 증거나 확인 불가는 503 |
| 원격 확인 중 프로젝트 정지 | 재검사 후 정보 반환 금지. 외부 호출 중 결제 DB 잠금 없음 |
| 이벤트 | 등록된 worker만 자기 프로젝트의 이벤트를 조회. 타 프로젝트는 404, 고객 권한은 403 |
| 부작용 | 읽기 계정으로 원장 변경 불가. 조회·거부 전후 거래·이력·이벤트 수 동일, 모의 PG 요청 0건 |

## 실행 경계

기본값은 비활성이다. 기존 [mock과 toss-test 설정](../README.md#기존-db로-앱-실행), V1·V3 공통 경로, V2·V4 mock 경로 및 기존 이력을 보존한다. v1은 명시적으로 활성화한 로컬 단일 mock 앱에만 연결한다. 기존 mock API와 v1은 각각 다른 DB와 계정으로 실행한다. 기존 거래에 프로젝트나 회원을 추정해 넣지 않는다.

[기동 검사](../src/main/java/dev/jjs/payment/v1/V1Database.java)는 별도 DataSource로 전용 DB와 두 로그인 계정을 확인한다. 전용 [V5](../src/main/resources/db/payment-v1/V5__project_registry_and_owned_payments.sql)는 payment_v1 스키마와 그 안의 독립 flyway_schema_history를 사용한다. 신규 이력의 첫 버전은 5다. 기존 DB에서 4 다음에 실행하는 방식은 지원하지 않는다. [Flyway 탐색 경로](https://documentation.red-gate.com/flyway/reference/configuration/flyway-locations-setting)와 [PostgreSQL 스키마](https://www.postgresql.org/docs/17/ddl-schemas.html)를 참고한다.

- 전용 빈 DB 이름은 jjs_payment_v1이다. 소유자 jjs_v1_owner와 조회자 jjs_v1_reader를 분리한다. 두 계정은 로그인 가능해야 하고 슈퍼유저·역할 생성·DB 생성·복제·RLS 우회 권한을 부여하지 않는다. 조회자에게 소유자 또는 전체 데이터 읽기·쓰기 역할을 상속하지 않는다.
- V5는 프로젝트·클라이언트·scope·상점·회원 연결과 거래를 만들고, 거래와 현재 작업의 상호 참조에 필요한 명령·시도·이력·결과 대기까지 함께 생성한다. 조회 계정에는 스키마 사용과 조회에 필요한 테이블·열의 SELECT만 부여한다. 결제 키, 멱등 검증값, 원본 이력은 조회할 수 없다. [PostgreSQL 권한](https://www.postgresql.org/docs/17/ddl-priv.html)
- 운영용 프로필과 등록 관리 API는 없다. V5는 프로젝트, 계정, 거래 데이터를 자동으로 넣지 않는다. [가상 데이터](../src/test/resources/v1-ownership.sql)는 테스트 전용이다. 운영 이전에는 마이그레이션을 앱과 분리하고 별도 권한·감사·비밀 관리 및 회수 절차를 검토한다.

## 로컬 설정과 등록

아래 항목은 저장소 밖 설정 또는 테스트 프로세스에서만 제공한다. 로컬 DB가 없는 경우 아래 자동 시험으로 재현할 수 있다.

| 설정 | 값 또는 조건 |
|---|---|
| payments.v1.database.enabled | true일 때 전용 DB와 두 조회 핸들러를 사용한다 |
| payments.v1.database.url | jdbc:postgresql://127.0.0.1:포트/jjs_payment_v1 |
| payments.v1.database.owner-password, reader-password | 각각 전용 소유자와 조회자 비밀값. 두 항목 모두 payments.v1.database 아래에 둔다 |
| payments.v1.security.enabled, issuer, secret | [인증 설정](v1-security.md#인증-설정). DB 모드에서는 정적 clients 매핑을 함께 설정할 수 없다 |
| payments.v1.orders.[프로젝트 ID] | url, client, audience, credential-ref, secret을 프로젝트별로 지정한다. 등록부와 동일한 대소문자를 사용한다. 비밀값은 DB에 저장하지 않는다 |

1. projects에 소유 조직과 HTTPS 확인·복귀·수신 주소를 비활성으로 등록한다. clients의 (issuer, azp)는 전체에서 유일하다. 고객은 CUSTOMER와 payments:read, 이벤트 복구는 WORKER와 payment-events:read 및 정확한 worker_subject가 필요하다. 두 용도의 audience는 payment-api다.
2. 주문 확인용 ORDER_CHECK는 해당 프로젝트에서 하나만 활성화한다. 별도 대상, orders:verify, credential_ref를 사용한다. 신규용 상점은 한 개만 지정하고 과거 결제의 상점과 소유자는 고정한다. 회원 재가입은 새 member_ref를 사용한다. 프로젝트 등록 변경 시 revision을 올린다.
3. [인증 필터](../src/main/java/dev/jjs/payment/security/PaymentAuthentication.java)는 서명과 온라인 상태를 확인한 뒤 [등록부](../src/main/java/dev/jjs/payment/v1/V1Store.java)에서 활성 프로젝트·클라이언트·용도·scope를 요청마다 조회한다. 미등록·회수 시 403, DB 확인 실패 시 503이다. 정적 매핑을 재사용하지 않는다.
4. [고객 조회](../src/main/java/dev/jjs/payment/v1/V1Reads.java)는 project_id, issuer, subject, payment_id가 일치하는 거래를 찾은 뒤 해당 member_ref와 원거래 값으로 [주문 확인](../src/main/java/dev/jjs/payment/v1/OrderReadVerifier.java)을 요청한다. DB와 설정의 호출 계정·대상·주소·비밀 참조가 일치해야 한다. 고객 토큰을 전달하지 않는다. 고정 발급자의 전용 Client Credentials로 READ만 요청한다. 응답의 상관 ID·작업·주문·결제·버전·금액·통화를 대조하고 DB 권한과 거래를 다시 읽는다. 조회 가능 동작 목록은 쓰기 구현 전까지 비워 둔다.
5. 이벤트는 프로젝트와 worker 주체·권한을 대조해 해당 프로젝트의 eventId 하나만 반환한다. 고객·다른 프로젝트에 원장을 노출하지 않는다. 두 GET 모두 PG를 호출하지 않는다.

루프백 HTTP 발급자는 임시 Keycloak 인증 시험용이다. 주문 확인 계약은 customerIssuer와 주문 서버 모두 HTTPS를 요구한다. 로컬 HTTP 발급자, 누락된 전용 설정, 인증 장애 또는 불일치한 주문 확인 응답으로 고객 거래를 반환하지 않는다. 실제 프로젝트가 계약을 구현하기 전까지 고객 조회의 정상 응답은 대역으로 검증한다.

## 검증 및 복구

결제 저장소 루트에서 실행한다. 마지막 명령은 [로컬 인증 도구](../../jjs-auth-server/README.md)와 비어 있는 18080·15432·18086 포트가 필요하다. 전용 DB는 매번 임시 클러스터에서 생성하고 종료한다.

```powershell
.\gradlew.bat clean build
node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs
..\jjs-auth-server\.venv\Scripts\python.exe -B -u .\verification\keycloak_reads.py --database
```

[재기동 시험](../src/test/java/dev/jjs/payment/V1DatabaseTest.java)은 V5 단일 적용과 Swagger 노출 경계를 확인한다. [소유권 시험](../src/test/java/dev/jjs/payment/v1/V1AccessTest.java)은 실제 PostgreSQL과 주문 확인 HTTP 대역을 사용한다. [Keycloak 시험](../verification/keycloak_reads.py)은 실행 JAR과 임시 realm을 연결한다.

문제가 생기면 신규 요청을 중단하고 전용 DB 설정을 끈 뒤 정적 인증 설정도 비활성화하여 재기동한다. V5 이력·소유권·거래는 보존한다. 기존 /api로 자동 우회하거나 Flyway clean 또는 임의 소유권 변경으로 복구하지 않는다.

## 2026-12-27 검증 기록

- 구현 전 정적 클라이언트 목록 없이 기동하면 인증 구성 오류가 발생했다. 첫 V5 시험에서 발급자 정규식의 SQL 구문 오류를 발견해 수정했다. 최종 시험에서 앱을 두 번 기동해 V5 성공 기록 1건과 기존 mock DB의 payment_v1 스키마 0개를 확인했다. 잘못된 DB·프로필 조합, 정적 매핑 혼용, 조회자의 소유자 권한 상속은 전용 마이그레이션 전에 거부했다.
- 전용 DB와 Swagger UI를 함께 켜도 명세에는 기존 /api 6개만 있었다. Git 기준 e7df5af와 V1~V4가 일치했다. 배포 JAR에 V5가 포함됐고 가상 등록·주문 데이터는 제외됐다.
- 같은 주체·주문번호의 GAME 10000원과 SHOP 30000원을 구분했다. 주문 확인 대역으로 정상 소유자의 200, 타인·타 프로젝트·재가입 404, 회원 정지 403, 금액 증거 오류 503과 확인 도중 등록 정지를 검증했다. DB 읽기 계정은 결제 변경과 PG 키 열 조회 권한이 없었다.
- 임시 Keycloak과 실행 JAR에서 동일한 토큰으로 프로젝트·클라이언트·scope 회수 후 각각 403을 확인했다. GAME 이벤트는 GAME worker 200, SHOP worker 404였다. DB 권한을 거두면 503, 복원하면 다시 200이었다. 주문 확인을 연결하지 않은 본인 거래는 503이었다. 가상 거래 2건·이력 4건·명령 3건·결과 대기 1건은 그대로였고 mock PG 요청 0건을 확인했다.
- 오프라인 clean build 4분 25초, Java 67건·JavaScript 8건 통과. 실패·오류·건너뜀 0건이다. 실서비스 주문 서버와 HTTPS 인증, 부하·복구 훈련, 결제 쓰기, 실제 PG 호출, 운영 DB 적용과 독립 검토는 범위 밖이다.
