# 결제 v1 인증 필터 인수 기준

2026-12-26 · [인증 설계](../../jjs-platform-docs/security/spring-security-integration.md) · [계약](../../jjs-platform-docs/contracts/payment-v1/README.md)

| 조건 | 기대 결과 |
|---|---|
| 두 단건 GET에 인증 누락, 쿠키만 사용, 잘못된 서명·발급자·대상·시간·종류, 비활성 | 401 UNAUTHENTICATED, Bearer challenge, 리다이렉트와 세션 생성 없음 |
| 유효 고객의 결제 조회, 등록 worker의 이벤트 조회 | 허용한 프로젝트와 주체만 다음 단계로 전달. 실제 거래 핸들러가 없으면 404 |
| 용도 교차, scope 누락, 미등록 클라이언트, 잘못된 worker 주체 | 403 FORBIDDEN |
| 인증 설정 없음, 서명키 서버 장애, 상태 확인 불가·잘못된 응답 | 검증이 필요할 때 503 UNAVAILABLE, 이전 성공을 재사용하지 않음 |
| 미구현 쓰기, 잘못된 메서드, 목록 및 미등록 경로 | 404로 차단. 결제·이력·mock PG 요청 각각 0건 |
| 인증 오류 | 안전한 code, message, traceId만 반환. X-Trace-Id와 일치, no-store, 비밀값 비노출 |
| 기존 로컬 실행 | 두 프로필의 기존 화면과 API 유지. 문서는 기존 mock 활성화 조건과 6개 작업 유지 |

## 동작 범위

[PaymentSecurity](../src/main/java/dev/jjs/payment/security/PaymentSecurity.java)가 다음 요청만 Bearer 인증 체인에 연결한다. 모든 경로가 세션·폼 로그인·Basic 인증·요청 캐시를 사용하지 않는다. [TraceFilter](../src/main/java/dev/jjs/payment/TraceFilter.java)는 인증 전에 요청별 UUID를 만든다.

| 경로 | 등록 유형 | 필수 scope |
|---|---|---|
| GET /v1/payments/{id} | CUSTOMER | payments:read |
| GET /v1/events/{eventId} | WORKER, 등록된 기계 주체와 sub 일치 | payment-events:read |
| POST /v1/payments, 2026-12-27 추가 | CUSTOMER. payments.v1.creation.enabled가 true일 때만 연결하며 기본은 404 | payments:create |
| POST /v1/payments/{id}/attempts, /confirm, 2026-12-28 추가 | CUSTOMER. payments.v1.approval.enabled가 true일 때만 연결하며 기본은 404 | payments:confirm |
| POST /v1/payments/{id}/reconcile, 2026-12-28 추가 | 위와 같음 | payments:reconcile |
| POST /v1/operations/commands/{commandId}/close, 2026-12-30 추가 | OPERATOR. acr이 payments.v1.security.operator-acr과 같아야 한다. payments.v1.closure.enabled가 true일 때만 연결하며 기본은 404 | payments:close |

등록부의 허용 작업과 토큰 scope에 모두 있는 권한만 부여한다. 조회·생성·승인·재조회·종결 권한은 서로 대신할 수 없다. 담당자 토큰으로 고객 경로를, 고객이나 서비스 계정 토큰으로 [종결 경로](v1-database.md#담당자-종결)를 쓸 수 없다. 정적 클라이언트 매핑은 조회만 허용하므로 결제 생성과 승인에는 [전용 DB 모드](v1-database.md)가 필요하다.

**기본 실행은 조회 핸들러를 열지 않는다.** 정적 매핑 시험에서는 올바른 인증도 MVC 도달 후 404를 받는다. 2026-12-27부터 [전용 DB 모드](v1-database.md)는 DB 등록부와 단건 조회 두 개를 활성화한다. 정적 클라이언트 매핑과 동시에 사용할 수 없다. 미구현 쓰기, 목록 조회, 다른 경로는 최종 체인에서 차단한다. 인증 통과만으로 회원·거래·이벤트 접근이 허용되지 않는다.

로컬 127.0.0.1의 mock과 toss-test에 한해 기존 HTML·정적 파일과 API 6개를 메서드별로 허용한다. 이 경로는 v1 토큰으로 권한이 확장되지 않는다. 기존 로컬 POST 네 개는 세션을 사용하지 않는다. Origin이나 Sec-Fetch-Site가 다른 출처를 가리키면 CSRF 예외가 적용되지 않는다. 두 헤더가 없는 로컬 도구 호출은 계속 허용하므로 로컬 전용 바인딩을 유지한다. [Swagger UI](mock-swagger.md)의 활성화 판단은 기존 MockDocsInitializer가 담당한다. 문서 경로는 해당 설정이 켜졌을 때 GET만 연다.

## 인증 설정

[PaymentAuthentication](../src/main/java/dev/jjs/payment/security/PaymentAuthentication.java)은 검증 설정이 없어도 인증 체인을 유지한다. 기본 로컬 실행에서는 토큰 검증이 필요한 요청에 503을 반환하며 인증 서버에 접속하지 않는다. 아래 설정은 격리 시험에서만 주입했다.

| payments.v1.security 하위 항목 | 의미 |
|---|---|
| enabled | 기본 false. true일 때 아래 설정을 검사한다 |
| issuer | 고정 Keycloak realm 주소. HTTPS 사용. 단일 mock 프로필과 127.0.0.1 바인딩일 때만 127.0.0.1의 HTTP를 허용한다 |
| secret | payment-api의 온라인 확인용 비밀값. 외부에서 주입하고 파일·명령 인자에 넣지 않는다 |
| clients.[azp].project | 해당 발급자에서 등록한 클라이언트의 프로젝트 |
| clients.[azp].purpose | CUSTOMER 또는 WORKER |
| clients.[azp].worker-subject | WORKER 전용 필수 sub. 고객용에는 지정하지 않는다 |

고정 issuer 하위의 certs와 token/introspect를 사용한다. RS256 서명, 정확한 issuer와 단일 payment-api 대상, 본문 typ, sub, 발급·만료·유효 시작 시각을 검사한다. 서명된 iat 누락은 거부한다. 매 요청에서 같은 토큰의 활성 상태와 주체를 대조한다. 연결 제한은 3초, 응답 제한은 5초이며 리다이렉트를 따르지 않는다. 최종 [PaymentCaller](../src/main/java/dev/jjs/payment/security/PaymentCaller.java)에는 프로젝트·발급자·클라이언트·주체·용도만 담는다.

## 재현

결제 저장소에서 기존 데모를 종료하고 다음 명령으로 검증한다. 세 번째 명령은 [인증 저장소의 로컬 도구](../../jjs-auth-server/README.md)가 설치된 Windows 환경에서 실행한다. 기존 Keycloak과 18080·15432·18086 포트를 공유하지 않는다.

```powershell
.\gradlew.bat clean build
node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs
..\jjs-auth-server\.venv\Scripts\python.exe -B -u .\verification\keycloak_reads.py
```

- [실행 JAR 시험](../src/test/java/dev/jjs/payment/PaymentSecurityTest.java)은 기본 설정의 거부 응답과 결제·이력·mock PG 원장을 대조한다.
- [필터 통합 시험](../src/test/java/dev/jjs/payment/PaymentBearerTest.java)은 일회용 서명키·루프백 인증 대역·실제 HTTP 서버와 테스트 전용 핸들러를 사용한다.
- [Keycloak 시험](../verification/keycloak_reads.py)은 임시 PostgreSQL 클러스터에 서로 다른 DB·계정으로 인증 서버와 결제 JAR을 실행한다. 두 프로젝트의 고객 위임과 worker, 용도 교차, 원본 웹 토큰, ID 토큰, 로그아웃 및 인증 서버 종료를 확인한다. 종료 시 임시 서비스와 데이터를 정리한다.

## 2026-12-26 검증 기록

1. 적용 전 단건 조회가 401 대신 404를 반환하는 것을 재현했다. 초기 통합에서 인증 서비스 예외도 404로 처리돼 Bearer 필터의 실패 처리기를 명시했다. 미설정·온라인 장애는 503으로, 유효하지 않은 인증은 401로 구분했다.
2. 첫 전체 빌드에서 웹 서버 없이 실행하는 지연 응답·재조회 경합·PG 대역 복구 시험이 HttpSecurity 빈을 찾지 못했다. 서블릿 웹 앱에서만 체인을 생성하도록 수정했다. 기존 시험의 입력·기대값은 유지했다.
3. 최종 오프라인 clean build는 13분 36초, Java 62건과 JavaScript 8건 통과. 실패·오류·건너뜀 0건이다. JVM 옵션은 TieredStopAtLevel=1, ActiveProcessorCount=2, UseSerialGC, 최대 힙 512MB였다. 기존 Swagger UI 3건도 포함된다.
4. 격리된 Keycloak 26.8.4에서 GAME·SHOP 위임과 worker의 각 조회는 미구현 핸들러의 404, 용도 교차는 403, 원본 웹 토큰·ID 토큰·로그아웃한 두 세션은 401, 인증 서버 중단은 503이었다. 결제·이력·mock PG 요청은 각각 0건이었다. 별도 테스트 핸들러에서 사용자·worker의 정상 인가와 프로젝트 일치도 확인했다.

## 후속 검증

실제 프로젝트 회원·주문 원장 연동, 쓰기 권한, 실거래 처리, 인증 서버 장기 장애와 키 교체, 발급자별 운영 신뢰 목록, 부하·대기열 상한과 독립 검토는 남아 있다. 현재 NimbusJwtDecoder가 제한 시간을 지정하는 데 사용하는 RestOperations 구현인 RestTemplate에는 제거 예정 경고가 있어 Spring 업그레이드 시 교체 경로를 재검토한다.

[Spring JWT 검증](https://docs.spring.io/spring-security/reference/servlet/oauth2/resource-server/jwt.html) · [다중 필터 체인](https://docs.spring.io/spring-security/reference/servlet/configuration/java.html) · [CSRF 설정](https://docs.spring.io/spring-security/reference/servlet/exploits/csrf.html) · [Keycloak 엔드포인트](https://www.keycloak.org/securing-apps/oidc-layers)
