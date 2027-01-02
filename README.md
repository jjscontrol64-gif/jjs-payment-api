# JJS Payment API

여러 자사 프로젝트가 공유하는 Spring Boot 결제 API를 개발한다. 독립 운영하는 Keycloak에서 로그인하고 각 프로젝트가 가입·프로필·주문을 관리한다. Payment API는 프로젝트별 거래를 격리하고 승인·조회·취소 및 장애 복구 결과를 해당 프로젝트에 전달한다. 외부 사업자 연동은 후속 검토 대상이다.

**현재 운영 투입 불가.** 위 구조는 개발 목표다. Keycloak 연동, 프로젝트·회원별 인가와 모의 승인은 [로컬 전용 v1](docs/v1-database.md)에서만 검증했다. v1 결과 전달과 가상 지급은 로컬 모의 거래만 지원한다. v1 전액 취소는 이행하지 않은 주문에 한해 모의 PG로만 지원한다. 결과가 불확실한 거래는 [자동 조회](docs/v1-database.md#자동-조회)로 복구하고, 취소는 정한 조건에서 [같은 작업 번호로 다시 보낸다](docs/v1-database.md#취소-자동-재전송). 그래도 끝나지 않는 거래는 서버가 PG 근거를 확인한 뒤 [담당자가 종결한다](docs/v1-database.md#담당자-종결). 세 기능은 기본으로 꺼져 있다. [운영 투입 기준](docs/jjs-payment-api-plan.md#운영-투입-기준)을 검증할 때까지 로컬 테스트 환경에서만 실행한다.

현재 구현은 10,000원 카드 일시불 테스트 주문, 전액 취소와 응답 유실 복구를 지원한다. 기본 `mock`과 토스 결제창형 `toss-test`는 모두 테스트용이다. 2026-12-27에 토스 테스트 서버로 10,000원 카드 승인 1건과 전액 취소 1건을 실행했고, 두 단계 모두 토스의 결제 키 조회 결과와 DB가 일치했다. 이 확인은 v1 이전 흐름에서 했다. 개발자센터 화면 대조는 하지 않았다. 토스를 v1에 잇는 [연결](docs/v1-database.md#토스-테스트-연결)은 가짜 토스 서버로 검증했고, 2027-01-02에 실제 테스트 승인과 전액 취소를 한 건씩 확인했다.

[기획서](docs/jjs-payment-api-plan.md) · [보안·인증 설계](../jjs-platform-docs/security/security-auth-plan.md) · [AI 개발·검증 절차](../jjs-platform-docs/development/ai-development-community-insights.md) · [초기 검토 기록](docs/jjs-payment-api-review.md) · [시연 가이드](docs/demo-guide.md) · [검증 결과와 남은 작업](docs/handoff.md)

공통 보안 설계와 개발 절차의 상대 링크는 같은 상위 폴더에 [jjs-platform-docs](../jjs-platform-docs/README.md)를 둔 구성에서 열린다. 이 저장소만 있어도 아래 로컬 빌드와 데모를 실행할 수 있다.

## Windows에서 실행

JDK 17과 첫 빌드의 의존성 다운로드가 필요하다. Gradle Wrapper 9.5.1, Spring Boot 4.2.1, Flyway, PostgreSQL 17.12를 사용한다. Gradle 자체는 설치된 JDK 21에서도 시작할 수 있으며 빌드와 테스트에 Java 17 도구 체인을 사용한다. 검증 환경은 Windows x64다.

```powershell
.\gradlew.bat clean build
node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs
.\gradlew.bat demo
```

테스트와 데모는 Zonky가 로컬에 실행하는 임시 PostgreSQL을 사용한다. Docker, 시스템 서비스, 외부 결제 키가 필요 없다. 최초 실행 시 Maven Central에서 플랫폼용 DB 바이너리를 받는다. 임시 DB는 루프백 전용이며 로컬 연결을 신뢰하므로 격리된 개발 PC에서 가상 데이터만 사용한다. 앱은 기본적으로 127.0.0.1의 8080 포트를 사용한다. **데모 종료는 첫 터미널에서 Enter**를 누른다. 강제 종료 시 DB 프로세스가 남을 수 있다. 데모를 다시 실행하면 새 DB가 생긴다.

### 브라우저에서 결제 흐름 검증

아래는 응답 유실 데모다. **정상 승인과 취소**는 별도 DB 설치 없이 `.\gradlew.bat demo --args=normal`로 시연한다. 두 모드는 한 번에 하나씩 실행한다. 정상 모드에서는 인증 성공 직후 이력 3건, 전액 취소 직후 5건이다. [시연 순서와 보류 거래 조사 방법](docs/demo-guide.md)을 참고한다.

데모가 준비되면 [로컬 결제 화면](http://127.0.0.1:8080/)을 연다. 모의 결제에서는 외부 SDK를 불러오지 않는다.

1. **테스트 주문 만들기**를 누르면 주소에 내부 ID가 남는다. 이 주소를 보관하거나 같은 브라우저의 첫 화면에서 최근 주문을 연다. 데모 종료 후 임시 DB가 사라지면 이전 주문은 조회되지 않는다.
2. **10,000원 결제하기**에서 인증 취소를 선택하면 주문이 결제 대기로 남는다. 다시 인증을 완료하면 데모는 승인 응답 유실을 일으킨다. 주소에 `id`만 남고 이력은 3건이다. 새로고침해도 같은 건수여야 한다.
3. **PG 결과 다시 확인**을 누르면 결제 완료와 이력 4건이 보인다. 화면의 새로고침은 자체 DB만 읽는다.
4. **전액 취소하기**에서 가상 사유를 입력하고 취소한다. 데모에서는 취소 확인 중 → 첫 조회 보류 → 두 번째 조회 취소 완료 순으로 진행한다. 최종 이력은 8건이다.

상태별로 허용된 작업만 표시한다. 요청 중에는 버튼을 잠근다. 인증을 시작한 탭의 sessionStorage에서 일회용 값을 확인하고, 주문번호와 금액이 일치할 때만 승인한다. 인증 복귀 시 주소에서 콜백 값을 제거한다. 브라우저의 최근 주문 저장소에는 프로필별 내부 ID만 남긴다. 인증 직후 승인 요청 전 창을 닫았다면 주문이 READY에 머물 수 있다.

### 콘솔에서 결제 흐름 추적하기

PowerShell에서 `.\gradlew.bat demo --console=plain`을 실행하고 브라우저에서 결제를 진행한다. 기본 `demo`와 정상 응답 모드 모두 [PaymentLog](src/main/java/dev/jjs/payment/PaymentLog.java)가 영어로 된 UTF-8 `key=value` 로그를 콘솔에 출력한다. 별도 로그 파일은 만들지 않는다. 애플리케이션 로그는 mock에서 DEBUG 이상, toss-test에서 INFO 이상이다.

아래는 기본 데모 실행 결과에서 시각과 ID를 생략한 예시다.

```text
WARN  PaymentLog event=pg_finished action=CONFIRM outcome=RESPONSE_LOST durationMs=11
WARN  PaymentLog event=payment_committed action=CONFIRM from=CONFIRMING to=UNKNOWN code=RESPONSE_LOST amount=10000 version=2
INFO  PaymentLog event=http_completed method=POST route=/api/payments/confirm status=202 durationMs=214
INFO  PaymentLog event=pg_finished action=LOOKUP outcome=DONE durationMs=9
INFO  PaymentLog event=payment_committed action=RECONCILE from=UNKNOWN to=PAID code=APPROVED amount=10000 version=3
```

- 한 주문은 결과 주소의 `id`와 같은 `paymentId`로 찾는다. `operationId`는 승인 또는 취소와 해당 작업의 재조회를 연결한다. HTTP 요청마다 새로 발급하는 `traceId`는 응답의 `X-Trace-Id`와 같다.
- `pg_started`와 `pg_finished`는 어댑터 호출과 관찰 결과다. 취소 조회 중 `outcome=DONE`은 원승인을 뜻할 수 있다. DB 커밋 뒤 출력하는 `payment_committed`의 `to`와 `code`로 실제 반영 결과를 확인한다. 장애나 프로세스 종료로 로그가 누락될 수 있으므로 최종 판단에는 상세 API의 DB 이력을 사용한다.
- `duplicate_request`는 중복 요청에 기존 상태를 반환한 경우다. `lookup_skipped`는 PG 조회가 필요 없거나 아직 기한 전인 경우에 DEBUG로 출력한다. `api_error`의 오류 코드는 같은 요청의 `http_completed`와 함께 확인한다. 시간 단위는 밀리초다.
- 요청 경로는 컨트롤러의 템플릿만 기록한다. 인증 헤더, 키, 쿼리, 요청·응답 본문, 취소 사유와 예외 메시지를 업무 로그에 넣지 않는다. 알 수 없는 PG 상태는 `UNRECOGNIZED`로 치환한다. HTTP 본문·SQL 바인드 디버그 로그는 켜지 않는다.

### PowerShell로 응답 유실 시연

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

두 프로필은 같은 PostgreSQL 서버에서 각자 전용 DB와 로그인 계정을 사용한다. 기존 `JJS_DB_URL`, `JJS_DB_USER`, `JJS_DB_PASSWORD`, `TOSS_CLIENT_KEY`, `TOSS_SECRET_KEY`는 더 이상 읽지 않는다. 아래 전용 변수로 전환한 뒤 앱을 다시 시작한다. 두 세트가 같은 셸에 남아 있어도 선택한 프로필의 설정만 사용한다.

| 프로필 | URL 환경변수와 기본 DB | 계정 환경변수와 기본값 | 필수 비밀번호 |
|---|---|---|---|
| mock | `JJS_MOCK_DB_URL` → `jjs_payment_mock` | `JJS_MOCK_DB_USER` → `jjs_mock` | `JJS_MOCK_DB_PASSWORD` |
| toss-test | `JJS_TOSS_TEST_DB_URL` → `jjs_payment_toss_test` | `JJS_TOSS_TEST_DB_USER` → `jjs_toss_test` | `JJS_TOSS_TEST_DB_PASSWORD` |

기본 주소는 `127.0.0.1:5432`다. 기본값을 쓰면 URL과 계정 변수는 생략할 수 있다. 이 로컬 앱은 `127.0.0.1` 또는 `localhost`의 단일 PostgreSQL JDBC 주소만 허용한다. 포트 변경은 가능하다. DB 이름과 계정은 표와 일치해야 하며 URL에 옵션이나 비밀번호를 붙이지 않는다. `SPRING_DATASOURCE_*`, `SPRING_FLYWAY_*` 등 공통 설정으로 덮어쓰지 않는다.

[기동 검사](src/main/java/dev/jjs/payment/PaymentDatabaseConfiguration.java)는 Spring 및 Hikari 설정을 검사한 뒤 Flyway와 앱이 같은 연결 풀을 쓰는지 확인한다. 마이그레이션 전에 PostgreSQL의 `current_database()`, `session_user`, `current_user`를 대조한다. 비밀번호가 비어 있거나 DB·계정이 다르면 앱이 중단된다. 별도 Flyway 접속 정보와 Flyway 비활성화도 허용하지 않는다. 기존에 다른 DB에 생성된 스키마나 주문은 자동으로 이동하거나 삭제하지 않는다.

직접 설치한 PostgreSQL 17을 사용한다면 로컬 서비스를 시작하고, 5432 포트의 테스트 인스턴스에 한해 아래 예시로 새 [계정](https://www.postgresql.org/docs/17/app-createuser.html)과 [DB](https://www.postgresql.org/docs/17/app-createdb.html)를 준비한다. PostgreSQL bin 디렉터리가 PATH에 있어야 한다. 이미 있는 DB를 다시 초기화하지 않는다. 아래 CLI 예시는 이번 검증에서 실행하지 않았다.

```powershell
createuser -h 127.0.0.1 -U postgres --pwprompt jjs_mock
createdb -h 127.0.0.1 -U postgres --owner=jjs_mock jjs_payment_mock
# toss-test를 사용할 경우 전용 DB와 계정도 준비한다.
createuser -h 127.0.0.1 -U postgres --pwprompt jjs_toss_test
createdb -h 127.0.0.1 -U postgres --owner=jjs_toss_test jjs_payment_toss_test
```

#### mock 실행

결제 저장소 루트에서 PowerShell을 연다. 아래 명령은 현재 셸에만 환경변수를 설정한다. 비밀번호와 키는 저장소·명령행 인수·로그에 남기지 않고 입력 프롬프트에서 입력한다. 작업이 끝나면 해당 셸을 닫는다. 셸을 열 때마다 입력하지 않으려면 [저장소 밖 설정 파일](#저장소-밖-설정-파일)을 사용한다.

```powershell
$env:JJS_MOCK_DB_URL = 'jdbc:postgresql://127.0.0.1:5432/jjs_payment_mock'
$env:JJS_MOCK_DB_USER = 'jjs_mock'
$env:JJS_MOCK_DB_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host 'Mock DB password' -AsSecureString)).Password
.\gradlew.bat bootRun --args="--spring.profiles.active=mock --payments.docs.enabled=true"
```

[결제 화면](http://127.0.0.1:8080/)과 [Swagger UI](http://127.0.0.1:8080/swagger-ui/index.html)에서 같은 모의 주문을 조회할 수 있다. Swagger UI는 위 명령에서 명시적으로 켰다. DB 설정 없이 실행하려면 기존 `.\gradlew.bat demo --args=normal`을 사용한다. 데모는 임시 클러스터에 전용 계정을 만들고 기존 로컬 DB를 사용하지 않는다.

최초 기동 시 Flyway가 프로필별 스키마와 테이블을 만든다. 외부 DB는 제약 위반 시 SQL 인자와 중복 키를 기록할 수 있다. 테스트 전 DB 관리자와 로그 상세값·바인드 변수 비기록 설정을 확인한다.

```powershell
# 문서를 끄고 정상 승인과 전액 취소를 시연하려면 기존 앱을 종료하고 실행한다.
.\gradlew.bat bootRun --args="--spring.profiles.active=mock"

# 응답 유실을 재현할 때는 위 앱을 종료한 후 실행
.\gradlew.bat bootRun --args="--spring.profiles.active=mock --payments.mock.lose-confirm-response=true --payments.mock.lose-cancel-response=true"
```

같은 DB에서 재시작한 뒤 보관한 내부 ID로 상세 조회한다. 테스트 전용 의존성과 데모는 배포용 JAR에서 제외된다.

#### 저장소 밖 설정 파일

`$env:`로 넣은 값은 셸을 닫으면 사라진다. 개인 개발 PC에서는 같은 이름의 값을 프로필별 파일에 두고 실행할 때 지정할 수 있다. 파일은 평문이므로 저장소 밖에 만들고 본인 계정만 읽도록 제한한다. 라이브 키와 운영 비밀번호는 넣지 않는다.

```powershell
New-Item -ItemType Directory -Force C:\Works\config\jjs-payment-api
icacls C:\Works\config\jjs-payment-api /inheritance:r /grant:r "${env:USERNAME}:(OI)(CI)F"
notepad C:\Works\config\jjs-payment-api\mock.properties
notepad C:\Works\config\jjs-payment-api\toss-test.properties
```

```properties
# mock.properties
JJS_MOCK_DB_PASSWORD=<mock DB 비밀번호>
```

```properties
# toss-test.properties
JJS_TOSS_TEST_DB_PASSWORD=<toss-test DB 비밀번호>
JJS_TOSS_TEST_CLIENT_KEY=<test_gck_로 시작하는 키>
JJS_TOSS_TEST_SECRET_KEY=<test_gsk_로 시작하는 키>
```

새 셸에서 프로필에 맞는 파일을 지정한다. 두 서버를 동시에 실행하지 않는다.

```powershell
.\gradlew.bat bootRun --args="--spring.profiles.active=mock --spring.config.additional-location=file:C:/Works/config/jjs-payment-api/mock.properties"
.\gradlew.bat bootRun --args="--spring.profiles.active=toss-test --spring.config.additional-location=file:C:/Works/config/jjs-payment-api/toss-test.properties"
```

- 같은 이름의 환경변수가 파일보다 우선한다. 이전 값이 남은 셸에서는 인증에 실패할 수 있다.
- 값에 `\`가 있으면 `\\`로 적는다. 파일은 BOM 없는 UTF-8로 저장한다. BOM이 있으면 첫 줄의 이름을 인식하지 못한다.
- 지정한 파일이 없거나 다른 프로필의 파일이면 앱이 중단된다.

2026-12-27 실행 JAR과 임시 PostgreSQL의 비밀번호 인증으로 두 프로필의 기동과 주문 생성, 위 거부 조건을 Linux에서 확인했다. 토스 키는 가상 값을 사용했다. 위 Windows 명령은 이 검증에서 실행하지 않았다.

## 토스 테스트 환경

1. [결제창형 가이드](https://docs.tosspayments.com/guides/v2/payment-widget/integration-window)와 [SDK 초기화 문서](https://docs.tosspayments.com/sdk/v2/js/environment)를 기준으로 같은 상점의 **주문서형·결제창형 테스트 키**를 준비한다. `JJS_TOSS_TEST_CLIENT_KEY`는 `test_gck_`, `JJS_TOSS_TEST_SECRET_KEY`는 `test_gsk_`로 시작해야 한다. 서버 프로세스 환경변수 또는 접근 권한을 제한한 [저장소 밖 설정 파일](#저장소-밖-설정-파일)로 주입한다. 키를 저장소·실행 인자·채팅·로그에 붙여 넣지 않는다. 누락, 라이브 키, 다른 제품 키는 시작 시 거부한다. 실제로 한 쌍인지 여부는 외부 검증이 필요하다.
2. 전용 PostgreSQL과 DB 접속 정보를 준비한다. 기본 DB URL은 `jdbc:postgresql://127.0.0.1:5432/jjs_payment_toss_test`다. 데모를 종료하고 아래 명령으로 기동한다. 설정 파일을 준비했다면 환경변수 대신 [파일을 지정하는 명령](#저장소-밖-설정-파일)을 사용한다.

```powershell
# mock 서버가 실행 중이면 먼저 종료한다.
$env:JJS_TOSS_TEST_DB_URL = 'jdbc:postgresql://127.0.0.1:5432/jjs_payment_toss_test'
$env:JJS_TOSS_TEST_DB_USER = 'jjs_toss_test'
$env:JJS_TOSS_TEST_DB_PASSWORD = [Net.NetworkCredential]::new('', (Read-Host 'Toss test DB password' -AsSecureString)).Password
$env:JJS_TOSS_TEST_CLIENT_KEY = [Net.NetworkCredential]::new('', (Read-Host 'Test client key' -AsSecureString)).Password
$env:JJS_TOSS_TEST_SECRET_KEY = [Net.NetworkCredential]::new('', (Read-Host 'Test secret key' -AsSecureString)).Password
.\gradlew.bat bootRun --args="--spring.profiles.active=toss-test"
```

3. 이 프로필에서는 Swagger UI가 열리지 않는다. 로컬 화면의 **토스 테스트** 표시를 확인한다. 주문 생성 후 [결제창형 SDK](https://docs.tosspayments.com/sdk/v2/js/payment-window)에서 카드 일시불을 선택한다. `paymentRequest`에서 카드와 할부 개월 0을 확인한 뒤 인증을 요청한다. 할부가 없는 5만 원 미만에서는 실제 SDK가 할부 값을 보내지 않으므로 값이 비어 있어도 진행하며, 승인 응답의 할부 개월은 서버가 다시 검사한다. 콜백에 쓰는 브라우저 저장소를 허용하고 같은 탭에서 진행한다. 키·콜백 URL·카드 정보가 포함된 네트워크 캡처는 공유하지 않는다.
   결제창이 인증 없이 닫히면 화면의 빨간 안내에 있는 코드를 확인한다. 같은 코드가 브라우저 콘솔에 `[checkout]`으로 남는다. SDK 오류 문장은 표시하지 않는다.

   | 코드 | 뜻 |
   |---|---|
   | `INSTALLMENT_MISSING` | 5만 원 이상인데 SDK가 할부 개월을 전달하지 않아 일시불인지 확인할 수 없음 |
   | `CARD_INFO_MISSING` | SDK가 카드 선택 정보를 전달하지 않음 |
   | `UNKNOWN/API_NO_RESPONSE` | 브라우저가 토스 API의 응답을 받지 못함. 네트워크나 확장 프로그램 차단을 확인 |
   | `UNKNOWN/API_HTTP_상태코드` | 토스 API가 해당 HTTP 오류로 응답함 |
   | `INSTALLMENT_NOT_ZERO` · `EASY_PAY_SELECTED` · `METHOD_NOT_CARD` | 할부, 간편결제, 카드 외 수단을 선택함 |
   | `WINDOW_CLOSED` | 사용자가 결제창을 닫음 |
   | `SDK_LOAD_FAILED` | 토스 SDK를 내려받지 못함 |
   | `NO_REDIRECT` | 오류 없이 끝났지만 카드 인증 화면으로 이동하지 않음 |
   | 그 밖의 대문자 코드 | [토스 SDK 에러 코드](https://docs.tosspayments.com/sdk/v2/error-codes)에서 확인 |

4. 승인 완료 후 새로고침과 재진입으로 APPROVED 이벤트 1건을 확인하고, 전액 취소 후 CANCELED 이벤트 1건을 확인한다. 토스 개발자센터 테스트 결제내역의 주문번호·승인액 10,000원·취소액 10,000원·잔액 0·상태를 대조한다. 결과가 불확실하면 기존 주문의 재조회만 사용한다.

| 프로필 | 가맹점 스키마와 Flyway 이력 | 마이그레이션 | PG |
|---|---|---|---|
| mock | payment_mock | V1~V4 | mock_pg |
| toss-test | payment_toss_test | 공통 V1·V3 | 고정된 토스 HTTPS 주소 |

프로필을 동시에 켜거나 스키마 설정이 맞지 않으면 마이그레이션 전에 중단한다. 같은 DB를 공유할 때도 별도의 스키마를 사용한다. 논리 격리이며 DB 사용자 권한까지 분리하려면 각 프로필별 전용 DB와 계정을 사용한다. 서버는 기본 루프백 주소를 유지하고 접근 로그·HTTP 디버그 로그를 켜지 않는다.

### 토스 요청과 보류 정책

[TossPaymentGateway](src/main/java/dev/jjs/payment/TossPaymentGateway.java)는 [코어 API](https://docs.tosspayments.com/reference)의 승인 POST, paymentKey 기반 조회 GET, 취소 POST를 호출한다. [인증과 멱등키](https://docs.tosspayments.com/reference/using-api/authorization)에 따라 서버에서 Basic 인증을 구성하고 POST에만 작업 UUID를 `Idempotency-Key`로 보낸다. 전액 취소에는 금액을 보내지 않는다. 연결 제한 5초, [응답 권장 시간](https://docs.tosspayments.com/resources/glossary/timeout)을 반영한 요청 전체 제한 60초, 처리 중 조회 대기 90초다. 리다이렉트와 자동 POST 재시도는 하지 않는다.

일반 카드의 `cancelRequestId`는 null이어서 취소 사유에 `[작업 UUID] `를 붙인다. 토스에서 입력할 수 있는 사유는 최대 161자다. 조회 응답에서 이 표식이 보존되고 단일 취소 이력의 DONE·전액·잔액 0과 결제 상태 CANCELED가 일치해야 확정한다. 표식 누락·변형은 보류한다. 실제 상점 응답의 표식 보존 여부는 미확인이다.

[오류 코드](https://docs.tosspayments.com/reference/error-codes)는 이력에 아래와 같이 기록한다. 오류 본문의 메시지는 사용자에게 전달하지 않는다. 오류만으로 최종 거절을 확정하지 않고 UNKNOWN으로 보류한다.

| 관찰 | 결과 코드 |
|---|---|
| 거래·세션 미발견 / 인증 오류 | NOT_FOUND / PG_AUTH |
| 멱등 처리 중 / 이미 승인·취소됨 | PG_PENDING / PG_CONFLICT |
| 카드 거절 / 기타 400 | PG_REJECTED / PG_INVALID_REQUEST |
| 시간 초과 / 연결 유실 | PG_TIMEOUT / RESPONSE_LOST |
| HTTP 429 또는 FORBIDDEN_CONSECUTIVE_REQUEST | PG_RATE_LIMITED |
| 5xx·PROVIDER_ERROR·기타 오류 / 잘못된 성공 본문 | UNAVAILABLE / PG_INVALID_RESPONSE |

조회 오류 NOT_FOUND도 미발견으로, INCORRECT_BASIC_AUTH_FORMAT은 PG_AUTH로 기록한다. 취소 오류 NOT_CANCELABLE_PAYMENT와 NOT_MATCHES_REFUNDABLE_AMOUNT는 PG_CONFLICT, REFUND_REJECTED는 PG_REJECTED로 분류한다. 이 코드는 조사 단서이며 취소 재요청 허가가 아니다. 요청이 제한되면 연속 조회를 멈춘다.

승인은 검증된 DONE과 카드 일시불 정보·원금 잔액을 확인한다. [SDK 선택 정보](https://docs.tosspayments.com/sdk/v2/js/payment-widget)의 CARD 경로에는 간편결제도 포함되므로 easyPay가 있으면 인증을 시작하지 않는다. 서버에서도 DONE의 method가 카드이고 할부 개월이 0인지 검사한다. 검증된 ABORTED·EXPIRED는 FAILED다. 토스 취소 거절 후 원승인 DONE만 확인되면 UNKNOWN으로 유지한다. 모의 PG의 REJECTED에 해당하는 확정 근거가 없으므로 새 취소를 열지 않는다.

## 현재 API

[Swagger UI 실행과 검증 기록](docs/mock-swagger.md) · 로컬 `mock`에서 `payments.docs.enabled=true`로 켰을 때만 아래 6개 작업을 제공한다. 기존 결제 화면은 설정과 관계없이 사용할 수 있다.

결제 API 5개 외에 화면 초기화용 `GET /api/checkout`이 프로필, 공개 클라이언트 키(mock은 null), 취소 사유 제한, 연결을 확인한 DB 이름과 서버 시작 시각을 반환한다. 결제 화면 위쪽에 모드·DB 이름·시작 시각을 표시하므로 테스트 전에 의도한 서버인지 확인한다. 비밀번호와 시크릿 키는 반환하지 않는다.

| 메서드 | 경로 | 동작 |
|---|---|---|
| POST | `/api/payments` | 요청 본문 없이 주문 생성, 201 |
| POST | `/api/payments/confirm` | 문자열 orderId·paymentKey, 양의 정수 amount 입력. 승인 처리 또는 기존 결과 반환 |
| GET | `/api/payments/{id}` | 가맹점 DB의 현재 상태와 이벤트 조회, 200 |
| POST | `/api/payments/{id}/cancel` | `{"cancelReason":"주문 취소"}`만 허용. 전액 취소 확정 또는 최종 거절 시 200, 확인 중 202 |
| POST | `/api/payments/{id}/reconcile` | 기존 PG 거래 조회. 확정 시 200, 보류 시 202 |

응답의 `id`와 `lookupUrl`로 기존 주문을 찾는다. `operation`은 최초에 null이며 이후 마지막 작업인 `CONFIRM` 또는 `CANCEL`을 유지한다. `UNKNOWN`일 때 이 값으로 어떤 결과를 기다리는지 구분한다. 상세 조회의 `events`에는 작업, 작업 ID, 전후 상태, 결과 코드, 요청별 traceId와 시각이 있다. 결제 키와 취소 사유는 반환하지 않는다.

- 동일 키와 금액으로 승인 요청을 반복하면 현재 상태를 반환한다. 취소 중이거나 취소 완료된 주문도 마찬가지다. 진행 중인 작업과 미확정 작업에는 202를 반환하며 GET은 항상 조회 성공 시 200이다.
- 취소는 `PAID`에서만 시작한다. 사유는 공백만으로 구성할 수 없으며 최대 길이는 mock 200자, toss-test 161자다. 금액 등 추가 필드는 400이다. 취소 진행 중에는 사유를 바꿔도 202, 취소 완료 후에는 200과 기존 결과를 돌려준다. 승인 미확정·거절·미승인 주문의 취소와 READY의 재조회는 409다.
- 오류 본문에는 `code`, `message`, `traceId`가 있다. 400은 `INVALID_REQUEST` 또는 `AMOUNT_MISMATCH`, 404는 `PAYMENT_NOT_FOUND`, 409는 `PAYMENT_CONFLICT`, 503은 `STORAGE_UNAVAILABLE`이다. 503 이후에는 기존 주문부터 조회한다.

## 처리 순서와 복구 한계

1. [PaymentService](src/main/java/dev/jjs/payment/PaymentService.java)가 주문과 입력을 확인한다. [PaymentStore](src/main/java/dev/jjs/payment/PaymentStore.java)가 조건부 UPDATE로 READY → CONFIRMING 또는 PAID → CANCELING 전환에 성공한 요청의 작업 ID, 시작 시각, 상태와 이력을 한 번에 커밋한다. 취소는 승인 키를 보존하고 새 작업 ID를 쓴다.
2. 가맹점 트랜잭션 밖에서 [PaymentGateway](src/main/java/dev/jjs/payment/PaymentGateway.java)를 호출한다. [모의 PG](src/main/java/dev/jjs/payment/MockPaymentGateway.java)는 `mock_pg.requests`에 호출을 개별 기록한다. 취소 시 `mock_pg.approvals`의 상태·잔액 변경과 `mock_pg.cancellations`의 작업별 결정·사유 저장을 한 SQL 문으로 커밋한다. 데모는 커밋 후 응답 유실 예외를 보낸다. 사유에는 가상 데이터만 쓴다.
3. 두 번째 가맹점 트랜잭션이 작업 ID·상태·버전을 비교해 상태와 이력을 함께 갱신한다. 검증된 원응답이나 조회 결과가 보류 기록과 충돌하면 해당 행을 잠그고 최신 버전을 읽는다. 같은 작업이 여전히 UNKNOWN일 때만 갱신한다. PG 대기 중에는 이 잠금을 잡지 않는다. 확정 상태와 다른 작업은 덮어쓰지 않는다.
4. `UNKNOWN`은 즉시, `CONFIRMING`과 `CANCELING`은 기본 90초 뒤 수동 재조회할 수 있다. 기한이 지나도 PG 쓰기를 반복하지 않는다. 조회 결과는 주문번호·결제 키·원금·KRW를 대조한 뒤 원래 작업별로 판정한다. 미발견·응답 누락·불일치는 미확정으로 둔다.

| 원래 작업 | 모의 PG에서 확인한 내용 | 결과 |
|---|---|---|
| 승인 | DONE, 잔액이 원금과 같고 취소 정보 없음 | PAID |
| 승인 | ABORTED 또는 EXPIRED | FAILED. 재시도는 새 주문으로 진행 |
| 취소 | CANCELED, 잔액 0, 같은 작업의 전액 취소 DONE | CANCELED |
| 취소 | DONE, 원금 전액 유지, 같은 작업의 전액 취소 REJECTED | PAID와 CANCEL_REJECTED 이력. 이후 새 취소 요청만 새 작업 ID로 허용 |
| 취소 | DONE만 확인, 부분 취소, 잔액 또는 이력 불일치 | UNKNOWN 유지. 재취소 금지 |

두 유실 설정은 각각 켤 수 있다. 모의 취소 유실 시 첫 순차 조회에만 이전 승인 상태를 보여 주며, 이후 조회는 저장한 결정을 반환한다. 기본값은 둘 다 꺼져 있다. 확정 거절은 테스트에서 해당 모의 승인 행의 `reject_cancel`을 설정해 재현한다.

### 확인 보류가 표시될 때

작업 시작 후 `payments.stale-after`(기본 90초)가 지난 시점에 상태가 UNKNOWN이면 결제 API의 `reviewRequired`가 true다. 서버는 응답 시점에 이 값을 계산한다. 열린 화면에서는 새로고침하거나 조회한 뒤 안내가 갱신된다. 확인 보류 자체는 새 상태나 이벤트를 만들지 않는다.

1. 같은 거래를 다시 승인하거나 취소하지 않는다. 결과 페이지의 내부 ID와 주문번호를 보관한다.
2. 주문번호와 금액을 토스 테스트 결제내역 또는 모의 PG 원장과 대조한다. 승인 미발견은 최종 실패를 뜻하지 않는다. 취소 조회에서 원승인만 보이면 취소 거절 여부도 알 수 없다.
3. 요청 제한이 풀리거나 거래 내역이 갱신된 뒤 **PG 결과 다시 확인**을 사용한다. 근거가 부족하면 계속 보류한다. DB를 직접 수정해 거래를 확정하지 않는다.

처리권 커밋과 PG 호출 사이에 앱이 종료되면 거래가 끝내 확인되지 않을 수 있다. 자동 대사와 POST 재시도는 없다. 모의 PG는 같은 PostgreSQL의 별도 스키마에 있다. 로컬 HTTP 연결 단절과 JVM 종료는 재현했으며 물리 DB 전체 장애와 실제 토스 연동은 미검증이다.

## 테스트

2026-12-20 Windows x64에서 PostgreSQL 17.12 통합 테스트와 로컬 HTTP 테스트를 포함해 **Java 53건, JavaScript 8건, 총 61건 통과**. 기존 58건과 로그 검증 3건 모두 실패·오류·건너뜀 0건이다. 당시에는 실제 토스 결제를 하지 않았고, 2026-12-27에 토스 테스트 서버로 10,000원 카드 승인 1건과 전액 취소 1건을 실행했고, 두 단계 모두 토스의 결제 키 조회 결과와 DB가 일치했다.

전체 Java 검증은 `.\gradlew.bat clean build`로 실행한다. SDK 이벤트와 보류 안내 테스트는 Node.js 22.17.0에서 별도 실행했다. 앱 실행에는 Node.js가 필요 없다. [5차 검증 기록](docs/handoff.md)에 시나리오별 결과, 결함 재현과 한계를 정리했다.

```powershell
.\gradlew.bat test --tests '*PaymentRecoveryTest' --rerun-tasks
.\gradlew.bat test --tests '*PaymentLoggingTest' --rerun-tasks
.\gradlew.bat test --tests '*PaymentRestartTest' --rerun-tasks
.\gradlew.bat test --tests '*PaymentCancel*' --tests '*PaymentLateResponseTest' --rerun-tasks
.\gradlew.bat test --tests '*ProfileIsolationTest' --tests '*TossPaymentGatewayTest' --rerun-tasks
.\gradlew.bat test --tests '*PaymentReconcileRaceTest' --tests '*PaymentPreGatewayCrashTest' --rerun-tasks
node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs
```

DB 통합 테스트는 전용 PostgreSQL을 실행한다. 앱 HTTP 테스트는 패키징한 앱을 별도 JVM의 임의 로컬 포트에서 검증한다. 늦은 승인 응답과 재조회 경합은 같은 JVM에서 실제 서비스와 DB를 사용해 응답 전달 순서를 제어한다. 토스 API 응답은 로컬 HTTP 대역으로 재현한다. Java 결과는 `build/reports/tests/test/index.html`과 `build/test-results/test/`에 생성된다. 테스트 중 제약 조건 위반 로그는 중복 키 및 이력 저장 장애를 주입한 결과다.
