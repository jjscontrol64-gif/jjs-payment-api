> **2026-12-28 이후의 상태와 다음 작업은 [플랫폼 인수인계](../../jjs-platform-docs/development/handoff.md)를 먼저 읽는다.** 아래는 이전 작업 기록이다.
>
> 2026-12-25 저장소 이전. 현재 결제 저장소는 C:\Works\backend\jjs-platform\jjs-payment-api다. 공통 문서의 이전 전 기준 커밋은 ab94922다. [플랫폼 구성 결정](../../jjs-platform-docs/decisions/0001-polyrepo.md)

# 2026-12-25 · 공통 결제 서비스 인수인계

**운영 투입 보류.** [기획서 v3.0](jjs-payment-api-plan.md)과 [보안·인증 설계 v2.0](../../jjs-platform-docs/security/security-auth-plan.md)에 따라 자사 프로젝트부터 연동한다. 공통 로그인은 독립 운영하는 Keycloak이 맡고, 가입과 주문은 프로젝트별로 분리한다. 외부 연동은 별도 개방 검토 대상이다. 이번 변경은 문서에 한정한다.

1. [위험별 개발 절차](../../jjs-platform-docs/development/ai-development-community-insights.md#위험별-개발-절차)에 따라 GAME과 SHOP 샘플의 회원·주문·접근 권한·부작용 표를 먼저 검토한다. API 및 이벤트 계약, 활성 회원과 주문 예약 확인 방법을 정한다.
2. 비운영 Keycloak 버전을 고정하고 공통 realm에 프로젝트별 웹·서비스 클라이언트를 구분한다. 고객 위임과 기계 토큰의 구분, 프로젝트 매핑, 취소 재인증, 계정 정지 전파를 검증한다. 실제 토큰은 기록하지 않는다.
3. 프로젝트별 결제 격리와 결과 전달을 구현한 뒤 [출시 검증](../../jjs-platform-docs/security/security-auth-plan.md#출시-검증)과 [운영 투입 기준](jjs-payment-api-plan.md#운영-투입-기준)을 함께 확인한다. Keycloak 장애·키 교체·DB 복원과 토스 테스트 상점 대조를 포함한다.

## 2026-12-26 · 로컬 DB 및 설정 격리

[프로필별 실행 안내](../README.md#기존-db로-앱-실행)와 [기동 검증 테스트](../src/test/java/dev/jjs/payment/DatabaseIsolationTest.java)를 참고한다. 아래 과거 기록의 공통 환경변수를 전용 변수로 교체한다. 기존 DB나 잘못된 위치의 주문은 이전하지 않았다.

| 검사 | 기대 결과 및 확인한 동작 |
|---|---|
| 두 프로필 변수와 예전 공통 변수를 동시에 설정 | 패키징한 앱에서 각 프로필로 생성한 주문이 해당 전용 DB에만 기록되고 테이블 소유자가 전용 계정과 일치 |
| 관리자 DB, 다른 DB·계정, 설정과 다른 실제 권한 계정, 비밀번호 누락, 이전 시크릿 키만 존재 | 기동 거부, 새 결제 스키마 0개 |
| 별도 Flyway 접속, Flyway 비활성화, Hikari의 DB 대상 변경 | 기동 거부, 새 결제 스키마 0개 |
| 동일 DB 스키마 격리 회귀 | 테스트 전용 진입점에서만 두 스키마를 함께 사용한다. 배포 JAR에 해당 진입점과 데모가 없는 것을 확인 |

변경 전 임시 관리자 DB에 mock 마이그레이션 4개가 적용되는 문제를 재현했다. 변경 후 별도 Flyway 설정 거부가 기대보다 일찍 발생해, 테스트에서 직접 발생한 예외와 감싸진 예외의 최종 원인을 같은 기준으로 비교하도록 고쳤다. Windows에서 `.\gradlew.bat clean build` 4분 53초, Java 60건과 `node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs` 8건 통과. 실패·오류·건너뜀 0건이다.

전체 회귀 종료 후 기존 DB 설정이 잘못된 경우에도 임시 PostgreSQL에서 정상 데모는 READY → PAID, 응답 유실 데모는 READY → UNKNOWN → PAID를 확인했다. 양쪽에서 HTML을 확인했고, 정상 데모에서 켠 Swagger UI와 명세 6개, 응답 유실 데모에서 비활성 명세 404를 확인했다. 두 데모를 정상 종료했다. 임시 DB는 루프백 신뢰 인증을 사용한다. 사용자 설치 DB의 비밀번호 인증, 실제 토스 상점·결제, 운영 환경 및 별도 사람 검토는 이 검증에 포함되지 않는다.

아래는 각 날짜의 검증 기록이다. 이전 차수의 종료 조건과 견적은 공통 서비스에 적용하지 않는다.

## 2026-12-24 · 운영 서비스 개발 인수인계

**운영 투입 보류.** [운영 투입 기준](jjs-payment-api-plan.md#운영-투입-기준)에 따라 판단한다. 이번 변경은 목표와 검증 기준에 한정된다. 아래 날짜별 기록의 종료 조건과 견적은 당시 검증 범위에만 적용한다.

1. **다음 개발** — 요청자의 신원을 확인하는 방법과 신뢰할 주문 출처를 정한다. 결제 생성 시 소유자를 서버에서 연결하고 조회·승인·취소·재조회마다 권한을 검사한다. 기존 소유자 없는 테스트 주문은 운영 데이터와 격리한다.
2. **검증** — 서로 다른 두 사용자와 미인증 요청으로 각 경로를 검증한다. 승인 요청이 사용하는 주문번호와 나머지 경로의 내부 ID를 모두 다룬다. 권한을 거부한 경우 응답에 거래 정보가 없고 모의 PG 호출 수, 결제 상태, 거래 이력이 그대로여야 한다.
3. **남은 운영 검증** — 토스 테스트 상점 거래 대조, 운영 환경 분리와 정보 보호, 장기 미확정 거래 대응, 부하·복원·롤백 검증 결과를 각각 기록한다.

## 2026-12-20 · 결제 콘솔 로그 추가

기준 커밋 `edc00da` 이후 [영어 UTF-8 콘솔 로그](../README.md#콘솔에서-결제-흐름-추적하기)를 추가했다. 결제 상태 정책과 DB 스키마는 유지했다. 요청 추적은 traceId, 주문 추적은 paymentId, 승인·취소별 재조회 추적은 operationId를 사용한다.

- Windows x64, 실제 PostgreSQL 17.12에서 `.\gradlew.bat clean build`가 3분 4초에 성공했다. 기존 Java 50건과 [PaymentLoggingTest](../src/test/java/dev/jjs/payment/PaymentLoggingTest.java) 3건, 별도 Node.js 8건을 합쳐 61건 통과, 실패·오류·건너뜀 0건이다.
- 새 테스트 3건은 구현 전 로그 부재로 실패했다. 추가로 첫 데모의 `nullevent` 접두어를 형식 검사로 재현하고 수정했다. 지연 제약 트리거로 이력 INSERT 후 커밋 실패를 주입해 503과 STORAGE_UNAVAILABLE, 완료 로그 0건을 확인했다. 합성 키·인증 헤더·쿼리·한글 취소 사유·줄바꿈이 포함된 임의 PG 상태가 자식 JVM 콘솔에 노출되지 않았다.
- 기본 데모에서 브라우저로 승인과 취소 응답 유실을 복구했다. 화면 이력과 DB 커밋 로그가 각각 8건으로 일치했다. 정상 모드에서 PowerShell로 승인과 취소를 두 번씩 요청했다. 각각 PG 호출 1회와 중복 로그 1건, 최종 이력 5건을 확인했다. 두 모드 모두 Enter로 종료했다.
- 검증 범위는 로컬 앱과 임시 DB다. 실제 토스 테스트 거래와 외부 DB 서버 로그는 확인하지 않았다. 아래 5차 결과의 외부 검증 과제는 그대로 남아 있다.

## 2026-12-19 · 5차 개발 및 최종 검증

[실행 방법](../README.md) · [시연 가이드](demo-guide.md) · [기획서](jjs-payment-api-plan.md) · [검토안](jjs-payment-api-review.md)

> **2027-01-02 추가** — 아래 표와 기록의 토스 "미수행"은 작성 당시 상태다. 이후 2026-12-27에 토스 테스트 서버로 10,000원 카드 승인 1건과 전액 취소 1건을 실행했고, 두 단계 모두 토스의 결제 키 조회 결과와 DB가 일치했다. 표의 나머지 시나리오를 실제 토스로 반복하지는 않았다.

**로컬 필수 시나리오 8개 통과. 실제 토스 테스트 거래는 미수행(당시).** 당시 검토안의 시연 A·B를 완료했고 C가 남았다. 실결제·공개 배포는 이 검증 범위에서 제외했다.

## 재현 기록

- 시작 시 main과 원격 main은 `8d917b8`에서 일치했다. 작업 트리는 깨끗했고 GitHub CLI에서 비공개를 확인했다. 기획서, 검토안, README와 인수인계를 읽고 코드 수정 전 기준 테스트를 실행했다.
- Windows x64, Gradle Wrapper 9.5.1, JDK 17.0.12 도구 체인, Spring Boot 4.2.1, Node.js 22.17.0. 임시 DB 시작 로그에서 PostgreSQL 17.12를 확인했다. H2 대체 없이 실제 DB를 사용했다.
- `.\gradlew.bat clean build`와 `node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs`를 각각 실행했다. Java 건수는 `build/test-results/test/TEST-*.xml`의 합계다. 브라우저 수동 확인은 아래 자동 테스트에 포함하지 않았다.

| 실행 | Java | JS | 실패 / 오류 / 건너뜀 |
|---|---:|---:|---|
| 변경 전, 빌드 2분 36초 | 44 | 6 | 0 / 0 / 0 |
| 변경 후 Git 추적 파일만 별도 경로로 추출, 빌드 2분 47초 | 50 | 8 | 0 / 0 / 0 |
| 변경 후 원본 경로, 빌드 2분 29초 | 50 | 8 | 0 / 0 / 0 |

별도 폴더는 기존 프로젝트 빌드 산출물과 로컬 설정 없이 실행했다. 설치된 JDK와 사용자 Gradle 캐시는 공유했다. 빈 PC에서의 최초 다운로드, 별도 설치한 PostgreSQL CLI, 다른 OS는 확인하지 않았다.

## 기획서 필수 시나리오 1~8

각 행의 호출 수는 모의 PG의 requests 원장에서 해당 작업을 집계한 값이다. 로컬 HTTP 대역은 TossPaymentGatewayTest에서 루프백 서버로 검증했다. 대역의 POST와 GET은 외부 거래로 집계하지 않는다.

| 번호와 방법 | 기대 | 실제 관찰 | 판정 | 관련 테스트 | 실제 토스 |
|---|---|---|---|---|---|
| 1. 10,000원 주문에 100원·소수 입력 | 400, 승인 0 | READY 유지, 승인 0 | 통과 | PaymentRecoveryTest | 미수행 |
| 2. 없는 주문·다른 키·다른 주문에 키 재사용 | 404·409, 원승인 보존 | 기존 PAID, 다른 주문 READY, 승인 총 1 | 통과 | PaymentRecoveryTest | 미수행 |
| 3. PG 쓰기를 막고 승인 10건 동시 시작 | 처리권 1건 | 대기 중 9건 CONFIRMING, 호출 1, 원장 1, PAID 1 | 통과 | PaymentRecoveryTest | 미수행 |
| 4. 모의 인증 후 브라우저 새로고침과 최근 주문 재진입 | 추가 승인 없음 | 정상 3건, 유실 복구 4건 유지. 각각 APPROVED 1건 | 통과 | 브라우저 수동, PaymentRecoveryTest 반복 요청, toss.test.mjs SDK 대역 | 미수행 |
| 5. 승인 기록 후 응답 유실 | 조회만으로 PAID | 모의 DONE과 자체 UNKNOWN 대조 후 승인 1·조회 1. HTTP 연결 종료 대역도 POST 1·GET 1 | 통과 | PaymentRecoveryTest, TossPaymentGatewayTest | 미수행 |
| 6. 승인 이벤트 저장 실패 후 새 JVM | 같은 작업을 조회로 복구 | 503, CONFIRMING 유지, 기한 경과 후 PAID. 승인 1·조회 1 | 통과 | PaymentRestartTest | 미수행 |
| 7. 동시 취소 2건과 완료 후 반복 | 취소 1회 | CANCELING 관찰, 호출 1·CANCELED 전이 1 | 통과 | PaymentCancelTest | 미수행 |
| 8. 취소 유실 후 원승인과 취소 결과 순차 조회 | 보류 후 전액 취소 | 첫 DONE에서 재취소 0, 다음 조회 CANCELED. 잔액 0, 취소 1·조회 2. HTTP 대역도 같은 순서 | 통과 | PaymentCancelTest, TossPaymentGatewayTest | 미수행 |

### 브라우저 및 운영자 확인

- 정상 모드에서 모의 인증 취소는 READY 1건과 실패 안내, 성공은 PAID 3건이었다. 두 복귀 주소에는 id만 남았다. 취소 후 이력 5건과 취소 버튼 숨김을 확인했다. 별도 주문의 동일 승인 두 번은 모두 PAID, APPROVED 1건이었다.
- 기본 데모에서 승인 유실 3 → 조회 복구 4 → 취소 유실 6건이었다. 실제 기본 90초 경과 후 새로고침에서 재요청 금지와 모의 원장 대조 안내를 확인했다. 이력은 6건이었다. 첫 조회로 원승인 안내 7건, 다음 조회로 취소 완료 8건, 새로고침 후 8건이었다. 두 모드 모두 Enter로 앱과 임시 DB를 종료했다.
- 화면은 좁은 폭에서 단일 열, 넓은 폭에서 주문과 이력 두 열로 표시됐다. 확인 중에는 결제·취소 대신 재조회만 제공한다. 장기 보류 조사와 읽기 전용 SQL은 [시연 가이드](demo-guide.md)에 있다.

## 코드 리뷰와 수정 근거

우선순위는 잘못된 거래 확정과 처리권 소진을 높음, 수동 조회 추가 필요와 진단 정보 노출 가능성을 중간으로 분류했다. 중복 승인·취소가 실제 발생한 사례는 이번 검증에서 관찰하지 않았다. 최종 JUnit XML에서 인증 헤더, 키 형태, 결제 키 쿼리와 중복 키 상세값 패턴 검출은 0건이었다. 외부 로그는 확인하지 않았다. 아래 결함은 각각 추가 테스트의 실패를 확인한 후 수정했다.

| 심각도 | 수정 전 재현과 영향 | 수정 및 재검증 |
|---|---|---|
| 높음 | PaymentRecoveryTest에서 숫자형 결제 키를 문자열로 변환해 202로 승인 처리에 진입했다. 잘못된 키가 주문을 선점할 수 있었다. | PaymentController에서 문자열 식별자와 정수 금액을 검증한다. 숫자 키와 NUL이 포함된 키·주문번호는 400, 생성 이력 1건과 PG 호출 0을 확인했다. |
| 높음 | 모의 DONE, 잔액 0인데도 서비스가 200으로 승인했다. 기존 토스 어댑터에는 잔액 검사가 있었다. | PaymentService가 원금 잔액과 취소 정보 부재를 공통 확인한다. PaymentRecoveryTest에서 202 UNKNOWN, 승인 1회. |
| 높음 | SDK 대역에서 간편결제도 CARD로 인증을 요청했다. HTTP 대역에서 method가 간편결제여도 카드 일시불 정보만 있으면 DONE을 수용했다. | toss.test.mjs에서 두 선택 객체의 easyPay를 각각 차단했다. TossPaymentGatewayTest에서 결제수단 불일치를 PG_INVALID_RESPONSE로 보류했다. 외부 인증 자체는 미확인이다. |
| 중간 | PaymentReconcileRaceTest에서 보류 2건이 차례로 버전을 바꾸면 확정 조회의 두 번째 갱신까지 실패했다. 조기 NOT_FOUND 뒤 원승인이 도착할 때도 PAID 대신 UNKNOWN이었다. | PaymentStore.finish가 확정 결과 저장 경합 시에만 FOR UPDATE로 최신 행을 잠그고 같은 작업의 UNKNOWN을 다시 검사한다. 두 경우 모두 PAID 한 번으로 끝났다. |
| 중간 | SDK 초기화 예외 원문이 화면에 전달될 수 있었다. toss.test.mjs에서 가상 오류 원문을 확인했다. | SDK 경계에서 자체 작성 문구만 허용했다. 대역의 오류 세부 문자열은 전달되지 않았다. 실제 인증 정보 유출을 관찰한 것은 아니다. |

### 동시성, 장애와 이력

- 재조회 4건 중 확정 1건과 늦은 보류 1건을 멈추고 보류 2건을 순차로 저장했다. 두 번째 보류는 이력 INSERT 직전 DB 잠금으로 정지시켜 확정 처리와 경합시켰다. 승인 1·조회 4, CREATED → CLAIMED → RESPONSE_LOST → PG_PENDING → PG_PENDING → APPROVED를 확인했다. 최종 PAID 뒤 도착한 보류는 이력을 바꾸지 않았다. 이력은 커밋된 상태 변경의 기록이며 PG 호출 전수 기록은 별도 원장이다.
- PaymentLateResponseTest와 PaymentReconcileRaceTest에서 이전 승인 성공과 이전 취소 거절이 이후 작업을 덮지 않았다. 취소 보류·확정의 두 전달 순서도 통과했다. 작업 UUID와 상태·버전을 계속 검증한다.
- PaymentRecoveryTest에서 재조회 확정 이력 INSERT를 막고 해당 임시 PostgreSQL 세션만 종료했다. 503과 UNKNOWN 3건 유지, 같은 앱의 다음 조회로 PAID 4건을 확인했다. 승인 1·조회 2였다. 서버 전체 장애나 디스크 손상은 재현하지 않았다.
- PaymentRestartTest와 PaymentCancelRestartTest는 승인·취소 각각 DB 결과 저장 실패 후 JVM 재시작, PG 쓰기 1·조회 1을 확인했다. PaymentPreGatewayCrashTest는 처리권 커밋 직후 JVM 종료 후 각 작업 PG 쓰기 0·조회 2, NOT_FOUND와 CANCEL_PENDING 보류를 확인했다. 새 작업 발급이나 자동 POST 재전송은 없다.
- 처리권과 결과 저장은 각각 짧은 트랜잭션이다. PG 대기 중 DB 행 잠금을 잡지 않는다. 상세 조회는 REPEATABLE_READ로 행과 이력을 읽는다. PaymentGateway, Flyway V1~V4와 프로필 격리를 유지했다. ProfileIsolationTest는 합성 키로 동일 DB의 두 스키마와 양방향 404, 모의 PG 호출 0, 토스 스키마 V1·V3을 확인했다.

## 공식 자료 대조와 검증 한계

2026-12-19에 다음 문서를 대조했다.

- [결제창형 가이드](https://docs.tosspayments.com/guides/v2/payment-widget/integration-window)와 [SDK](https://docs.tosspayments.com/sdk/v2/js/payment-window)의 widgets, setAmount, renderPaymentWindow, paymentRequest, requestPayment 및 같은 탭 복귀를 확인했다. [선택 정보](https://docs.tosspayments.com/sdk/v2/js/payment-widget)에서는 앱카드·간편결제도 CARD 경로이며 일시불은 0이다. 이 프로젝트에서는 일반 카드 일시불만 허용한다.
- [코어 API](https://docs.tosspayments.com/reference)의 승인 POST, 결제 키 조회 GET, 전액 취소 POST와 금액 생략, 사유 200자, 일반결제 cancelRequestId의 null을 대조했다. 사유 앞 39자를 쓰는 작업 UUID는 자체 규칙이다. 로컬 HTTP 대역의 동일·다른 UUID 판별을 확인했다. 외부 보존 보장은 없다.
- [인증과 멱등키](https://docs.tosspayments.com/reference/using-api/authorization), [타임아웃](https://docs.tosspayments.com/resources/glossary/timeout), [오류 코드](https://docs.tosspayments.com/reference/error-codes)를 대조했다. POST에만 작업 UUID를 사용한다. 15일 경과도 재전송 근거가 아니다. 권장 읽기 시간은 60초이고 구현은 연결 5초, 본문을 포함한 전체 요청 60초라 읽기 여유가 더 짧을 수 있다. 90초는 처리 중 조회 허용 기준이다. 단축 타임아웃, 연결 종료, 307과 오류 응답은 루프백에서만 검증했다.
- TOSS_CLIENT_KEY와 TOSS_SECRET_KEY가 프로세스·사용자·시스템 환경에 모두 없었다. 실제 전용 DB, 상점 키 쌍, TLS, SDK, 카드 인증, 성공·실패 복귀, 승인·조회·전액 취소, 중복 요청, UUID 보존, 개발자센터 대조는 미수행이다. [테스트 환경](https://docs.tosspayments.com/guides/v2/get-started/environment) 거래도 실출금·정산·운영 안정성을 입증하지 않는다.
- 수동 조회에 의존하므로 호출 직전 장애는 장기 미확정으로 남을 수 있다. 취소 최종 거절 후 새 요청 의도와 지연된 클라이언트 반복 요청을 구분하는 별도 키는 없다. 토스 오류나 원승인만으로 재취소를 허용하지 않는다. 단일 사용자 루프백 한정이며 운영 인증·거래별 권한, 외부 DB 로그 설정과 물리 장애 대응은 검증 범위 밖이다.

## 5차 토스 테스트 연동의 잔여 작업과 견적

실제 테스트 상점 시연과 응답 차이 수정에 개발자 단독 **2~5시간**, Codex 병행 시 사람 **1~3시간**으로 추정했다. 키 발급·계정 준비 대기와 큰 계약 변경은 제외했다. 사람 투입 시간과 크레딧은 미측정이다.

### 외부 검증을 재개할 때 사용할 프롬프트

> JJS Payment API의 남은 토스 테스트 시연만 진행해 주세요. README와 docs/handoff.md의 5차 결과를 읽고 Git 변경을 보존하세요. 테스트 키 쌍은 서버 환경변수의 준비 여부만 확인하세요. 전용 DB와 payment_toss_test 스키마를 확인한 후 테스트 주문 10,000원 일반 카드 일시불로 인증 취소·실패 복귀와 성공 복귀를 확인하세요. 카드 인증과 개발자센터 로그인은 사용자에게 넘기세요. 승인·조회, 새로고침과 재진입, 전액 취소와 중복 방지, 취소 사유 UUID 보존, 개발자센터와 DB 금액·잔액·상태 대조, 프로필 격리를 확인하세요. 증거가 부족하면 보류하고 재전송하지 마세요. 키·콜백 원문·인증 헤더 기록, 실결제, 공개 배포, V1~V4 변경은 금지합니다. 차이가 있다면 재현 테스트부터 작성하고 전체 검증과 문서 갱신 후 종료 가능 여부를 보고하세요.

---

# 이전 개발 기록

아래 내용은 각 차수 당시의 관찰과 추정이다. 현행 정책과 잔여 작업은 위 5차 기록을 기준으로 한다.

## 2026-12-19 · 4차 개발 — 동시 재조회와 PG 호출 전 장애 복구

[실행과 재현](../README.md) · [기획서](jjs-payment-api-plan.md) · [리뷰](jjs-payment-api-review.md) · [AI 개발 참고 자료](../../jjs-platform-docs/development/ai-development-community-insights.md)

## 4차 개발 인수인계 지침

당시 작업 경로는 `C:\Works\website\jjs-payment-api`, 원격은 [비공개 저장소](https://github.com/jjscontrol64-gif/jjs-payment-api)의 main이다. 4차 작업 시작 시 로컬과 원격은 `6583039`에서 일치했고 미커밋 변경은 없었다. PostgreSQL과 모의 PG를 사용하는 단일 Spring Boot 구조, 수동 재조회, 작업별 UUID, Flyway V1~V4를 유지했다.

**당시 토스 외부 검증은 미수행이었다. 2026-12-27에 승인과 전액 취소를 한 건씩 확인했다.** TOSS_CLIENT_KEY와 TOSS_SECRET_KEY가 프로세스·사용자·시스템 환경에 없었다. 값은 출력하지 않았다. 실제 카드 인증·토스 테스트 거래·개발자센터 대조는 남았다. 실결제와 공개 배포는 하지 않았다.

### 재현 순서

1. 기획서·리뷰·README와 이 문서를 확인한 뒤 아래 명령으로 기준 상태와 회귀 여부를 점검한다. Java 17 도구 체인과 Node.js가 필요하다. 실제 임시 PostgreSQL은 테스트가 실행한다. 별도 DB와 외부 결제 키는 필요 없다.

```powershell
git status --short --branch
git log -3 --oneline
.\gradlew.bat clean build
node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs
```

2. 경합과 강제 종료만 다시 확인할 때는 아래 명령을 사용한다. Gradle 단일 테스트 실행은 직전 결과 파일을 교체하므로 전체 빌드 보고서를 보존하려면 마지막에 전체 빌드를 실행한다.

```powershell
.\gradlew.bat test --tests '*PaymentReconcileRaceTest' --tests '*PaymentPreGatewayCrashTest' --rerun-tasks
```

3. 화면에서는 `.\gradlew.bat demo`로 모의 인증을 완료한 뒤 승인 UNKNOWN에서 기본 90초 경과 후 새로고침한다. 확인 보류와 모의 PG 대조 안내가 나타나야 한다. 수동 조회 후 PAID에서 안내가 사라져야 한다. 취소도 같은 방식으로 확인한다. 첫 조회에서 원승인만 보이면 계속 보류하고, 두 번째 조회에서 CANCELED와 최종 이력 8건을 확인한다. Enter로 앱과 DB를 종료한다.

### 장애별 판정 기준과 결과

| 상황 | 재현 및 판정 |
|---|---|
| 승인·취소 각각 두 조회가 동시에 확정 | [PaymentReconcileRaceTest](../src/test/java/dev/jjs/payment/PaymentReconcileRaceTest.java)가 실제 모의 원장을 조회하고 응답 전달을 멈춰 같은 버전에서 경합시킨다. 두 응답 모두 같은 최종 상태, 버전 증가 1, 해당 작업 완료 이벤트 1건. 취소는 사전에 첫 지연 조회 1회를 소진한다. |
| 취소 보류와 확정이 경합 | 수정 전 보류가 먼저 저장되면 확정 응답이 버전 충돌로 무시되어 CANCELED 대신 UNKNOWN이 남았다. [PaymentStore.finish](../src/main/java/dev/jjs/payment/PaymentStore.java)가 확정 재조회 결과에 한해 같은 작업 ID의 최신 UNKNOWN을 확인하고 상태·버전을 다시 비교해 DB 갱신을 한 번 더 시도한다. 두 전달 순서 모두 최종 CANCELED 1건. PG 취소 1회, 조회 2회. |
| 과거 취소 거절이 새로운 취소보다 늦게 도착 | 이전 취소 거절로 PAID가 된 뒤 새 작업 ID로 취소를 시작한다. 오래된 거절 응답이 새 UNKNOWN의 버전과 상태를 바꾸지 않는다. 이후 새 작업의 조회로만 CANCELED를 확정한다. |
| 처리권 커밋 직후 PG 호출 전 강제 종료 | [PaymentPreGatewayCrashTest](../src/test/java/dev/jjs/payment/PaymentPreGatewayCrashTest.java)가 승인용 주문과 취소용 기승인 주문을 준비한다. [테스트 전용 리스너](../src/test/java/dev/jjs/payment/ClaimPauseApplication.java)가 두 처리권 트랜잭션의 afterCommit에서 멈춘다. 별도 연결로 두 CLAIMED를 확인하고 자식 JVM만 강제 종료한다. 기존 PostgreSQL에서 새 JVM을 띄워 두 작업 ID의 보존을 확인한다. |
| 재시작 뒤 동일 요청·조회 반복 | 기한 전에는 202와 조회 0회. 작업 시작 시각을 2분 전으로 옮긴 뒤 각 작업의 조회 2회와 중복 요청에도 승인 NOT_FOUND·취소 CANCEL_PENDING으로 UNKNOWN 유지. 두 작업의 PG 쓰기는 각각 0회. 전체 원장에는 준비용 승인 1건만 남는다. |
| 장기 미확정·외부 오류 | UNKNOWN이고 작업 시작 시각에서 기본 90초가 지났으면 서버가 응답에 reviewRequired=true를 표시한다. 새로고침은 상태·이력·PG 호출을 바꾸지 않는다. [토스 오류 문서](https://docs.tosspayments.com/reference/error-codes)를 대조해 미발견·인증·반복 요청 제한·취소 충돌·거절·일시 오류를 구분했다. 오류 단독으로 PAID·FAILED를 만들지 않는다. |

### 4차 실행 기록

- Windows x64, PostgreSQL 17.12. 변경 전 Java 29건이 2분 20초에 통과했고 기존 JavaScript 3건도 통과했다. 수정 전 경합 테스트에서 보류 선착순 1건의 실패를 확인했고, 수정 후 경합 5건과 별도 JVM 강제 종료 1건이 통과했다.
- 최종 `.\gradlew.bat clean build`는 2분 28초에 성공했다. JUnit XML 9개에서 **Java 44건 통과**를 확인했다. 기존 29건에 경합 5건, 호출 전 종료 1건, 장기 보류 1건, 로컬 HTTP 오류 응답 8건을 추가했다. 별도 Node.js 실행은 **JavaScript 6건 통과**다. 두 실행 모두 실패·오류·건너뜀은 0건이다.
- 브라우저는 해당 데모 프로세스만 `payments.stale-after=1ms`로 단축했다. 새로고침 전후 승인 보류 3건, 승인 확정 4건, 취소 보류 6건, 원승인 안내 7건, 취소 확정 8건을 확인했다. 앱과 임시 DB는 정상 종료했다. 기본값 90초는 바꾸지 않았다.

## 세션 3의 결정과 검증

- [설정](../src/main/java/dev/jjs/payment/CheckoutConfiguration.java)에서 활성 프로필과 DB·Flyway 설정 조합을 기동 전에 검사한다. V1~V4 변경 없이 mock은 payment_mock과 mock_pg, toss-test는 payment_toss_test와 V1·V3만 사용한다. 환경변수 TOSS_CLIENT_KEY·TOSS_SECRET_KEY는 결제창형 테스트 키 형식만 허용한다. 화면 설정 API에는 시크릿을 포함하지 않는다.
- [토스 어댑터](../src/main/java/dev/jjs/payment/TossPaymentGateway.java)는 HTTP/1.1, 연결 5초·전체 60초, POST 멱등키로 작업 UUID를 사용한다. 리다이렉트와 자동 POST 재전송을 막았다. 전체 거래 검증 없이 오류 본문만으로 FAILED나 PAID를 만들지 않는다. 공식 자료와 오류 분류는 [README](../README.md)에 정리했다.
- [카드 결제창](../src/main/resources/static/toss.js)은 결제창형 V2의 widgets를 사용한다. 결제수단과 일시불 여부를 확인한다. 중복 요청과 창 취소 후 대기 중이던 결제 이벤트를 차단한다. 일반 카드 취소의 cancelRequestId는 null이므로 전액 취소 사유에 작업 UUID를 넣는다. 사용자 사유는 토스 161자, 모의 200자다.
- [화면](../src/main/resources/static/checkout.js)은 주문 생성 직후 내부 ID를 URL에 남긴다. 인증 복귀 시 쿼리를 정리하고 세션의 일회용 값·주문번호·금액·READY를 확인해 승인한다. 새로고침은 GET만 실행한다. 주문 ID로 재진입해도 새 작업을 발급하지 않는다.

| 검증 | 결과 |
|---|---|
| 변경 전과 최종 `.\gradlew.bat clean build` | Windows x64, Java 17, 실제 PostgreSQL 17.12. 기준 20건 1분 37초, 최종 **29건 2분 1초**, 각각 실패·오류·건너뜀 0. 기존 20건 모두 통과 |
| [ProfileIsolationTest](../src/test/java/dev/jjs/payment/ProfileIsolationTest.java) | 2건. 구현 전 toss-test 기동 실패 재현. 구현 후 동일 DB에 두 JAR 프로세스를 띄워 양방향 상세·승인·취소·재조회 404, 모의 PG 요청 0, 테스트 스키마 V1·V3 확인. 프로필 혼합·스키마 오설정 거부 |
| [TossPaymentGatewayTest](../src/test/java/dev/jjs/payment/TossPaymentGatewayTest.java) | 7건. 루프백 HTTP에서 Basic·멱등키·경로 인코딩·취소 사유 표식·결제 정보 검증·오류 분류·연결 종료·307·본문 지연을 검사. 실제 PG 대신 로컬 응답을 제공하고 PostgreSQL 저장소와 어댑터를 조합해 승인·취소 유실 후 조회 복구 확인 |
| `node --test src/test/js/toss.test.mjs` | Node 22.17에서 3건 통과. SDK 대역으로 중복 이벤트, 창 닫기 직후 이벤트, 일시불 정보 누락과 할부·타 수단 차단 확인. Gradle과 별도 실행 |
| `.\gradlew.bat demo --console=plain`와 브라우저 | 모의 인증 취소 후 READY 1건, 성공 후 주소에 id만 유지. 새로고침 전후 3건, PAID 재진입 전후 4건, 취소 유실 6건 → 보류 7건 → CANCELED 8건. 최종 새로고침에도 8건. Enter로 앱·DB 정상 종료 |

## 세션 2의 결정과 검증

- V1·V2를 유지했다. [V3](../src/main/resources/db/migration/V3__payment_cancellation.sql)는 작업과 상태의 허용 조합을 제한한다. [V4](../src/main/resources/db/mock/V4__mock_cancellations.sql)는 기존 DONE 잔액을 원금으로 채우고 취소 원장과 성공 건의 결제 키 유일성 제약을 추가한다. 기존 승인 키는 유지하고 현재 작업 ID만 교체한다. 과거 작업 ID는 이벤트에 남는다.
- [PaymentStore](../src/main/java/dev/jjs/payment/PaymentStore.java)의 PAID → CANCELING 갱신은 읽은 버전과 일치해야 한다. 처리권 경합에서 지면 현재 상태를 반환한다. 동일 결제의 취소 중·완료 후 반복 요청은 사유가 달라도 PG를 호출하지 않는다. 최종 거절로 PAID 복귀 후 도착한 요청은 새 작업이다. 클라이언트 재전송과 새 의도를 구분하는 별도 요청 키는 없다.
- [PaymentService](../src/main/java/dev/jjs/payment/PaymentService.java)는 공통 식별자·원금·통화 검증 뒤 승인과 취소를 분리한다. 취소 작업의 DONE 단독은 CANCEL_PENDING으로 보류한다. 같은 작업의 취소 성공·전액·잔액 0·CANCELED를 모두 확인한다. 전액 거절 REJECTED와 원승인 DONE·원금 잔액이 함께 확인돼야 PAID로 복귀한다. REJECTED는 모의 PG의 명시적 결정이며 실제 토스 매핑은 미정이다.
- [모의 PG](../src/main/java/dev/jjs/payment/MockPaymentGateway.java)는 상태·잔액 변경과 취소 이력을 한 SQL 문으로 커밋한다. 유실 모드에서 성공 후 첫 순차 조회는 원승인만 반환한다. 조회 응답을 지연시키는 설정과 호출 수를 PostgreSQL에 보관한다. 오류 주입용 설정은 README를 참고한다.

| 실행·테스트 | 관찰한 결과 |
|---|---|
| 변경 전 `.\gradlew.bat clean build` | PostgreSQL 17.12, 48초. 기존 12건 통과, 실패·오류·건너뜀 0 |
| 구현 전 실패 재현 | 동시 취소와 응답 유실 요청에 404. 후속 검증에서 숫자 사유가 문자열로 변환되어 200으로 취소되던 문제도 재현하고 수정 |
| 최종 `.\gradlew.bat clean build` | Windows x64, JDK 17 도구 체인, PostgreSQL 17.12. 1분 33초, **20건 통과**, 실패·오류·건너뜀 0. 결과는 `build/test-results/test/*.xml` |
| [PaymentCancelTest](../src/test/java/dev/jjs/payment/PaymentCancelTest.java) | 6건, 18.385초. 동시 취소·반복, 유실과 조회 지연, 거절 후 새 작업, 불일치·누락·부분 취소 보류, 입력·상태 검사 |
| [PaymentCancelRestartTest](../src/test/java/dev/jjs/payment/PaymentCancelRestartTest.java) | 1건, 20.254초. V2 승인 샘플을 V4로 이전. 취소 완료 이벤트 INSERT 실패로 503과 CANCELING 유지. 새 JVM에서 기한 경과 후 같은 작업으로 복구. PG 기록 CANCEL 1, LOOKUP 1 |
| [PaymentLateResponseTest](../src/test/java/dev/jjs/payment/PaymentLateResponseTest.java) | 1건, 7.905초. 같은 JVM에서 실제 서비스와 PostgreSQL을 사용해 승인 응답 전달 전 재조회와 취소를 완료. 뒤늦은 DONE 반영 시도에도 CANCELED와 이벤트 5건 유지 |
| 기존 승인 회귀 | PaymentRecoveryTest 11건 15.712초, PaymentRestartTest 1건 18.614초. 승인 미확정 중 취소 409·호출 0 검사 추가. 기존 승인 복구와 새 JVM 복구 통과 |
| `.\gradlew.bat demo --console=plain` | PowerShell에서 승인·재조회 후 PAID. 이어 취소 → 조회 → 취소 → 조회 → 취소로 202·202·202·200·200 확인. 전체 이벤트 8건, 마지막 CANCELED 1건. Enter로 앱과 DB 종료 |

## 세션 1의 설계 판단

- 단일 Spring Boot와 Spring JDBC로 시작했다. 결제 한 건의 소유권은 PostgreSQL 조건부 UPDATE와 UNIQUE 제약이 보장한다. 별도의 Redis 락이나 큐를 운영할 필요가 없다. 결제 행과 이벤트는 한 트랜잭션에서 처리하며 GET은 동일한 스냅샷에서 둘을 읽는다.
- 처리권 확보와 결과 저장은 각각 짧은 트랜잭션이다. 서비스 진입 시 주변 트랜잭션을 거부한다. PG 자체 호출 기록과 승인 원장은 별도 스키마에서 독립적으로 커밋한다. 호출 수와 중복 제거 후 승인 수를 별도로 검사한다. DB 인스턴스를 공유하므로 DB 전체가 불능인 경우 양쪽 모두 중단된다.
- 수동 재조회만 지원한다. 상세 조회와 반복 승인 요청은 PG 재조회를 발생시키지 않는다. 최근 CONFIRMING은 202, 오래된 CONFIRMING과 UNKNOWN은 조회 대상으로 둔다. 미발견은 가맹점 주문 없음과 구분한다. 오래 미확정인 거래가 남는 비용을 감수한다.
- [토스 코어 API](https://docs.tosspayments.com/reference)의 paymentKey 조회, DONE·ABORTED·EXPIRED 및 취소 상태를 대조했다. 외부 상태를 로컬 정책으로 변환하기 전에 주문번호·키·통화·원금을 검사한다. 200자까지의 결제 키는 분해하지 않는다. 예상 밖 부분 취소는 확인을 보류한다.
- [권장 읽기 시간 60초](https://docs.tosspayments.com/resources/glossary/timeout)를 참고해 조회 허용 기한을 잠정 90초로 두었다. 토스 연결·읽기·DB 저장 시간을 측정해 조정한다. [멱등키의 15일 유효 기간](https://docs.tosspayments.com/reference/using-api/authorization)이 만료돼도 기존 거래 재승인 근거로 쓰지 않는다. 다음 어댑터에서 작업 UUID를 POST 멱등키에 연결하고 자동 재시도는 끈다.
- Docker와 PostgreSQL CLI가 발견되지 않아 테스트 전용 Zonky로 실제 PostgreSQL을 띄웠다. 별도 서비스 설치는 필요 없다. x64 Windows에서 검증했으며 Mac·Linux 및 기존 DB에 대한 bootRun은 미검증이다. 향후 테스트 PG용 스키마와 Flyway 이력을 mock 환경에서 분리한다. 모의 원장용 V2는 mock에서만 실행한다.
- 독립 읽기 전용 검토를 한 차례 진행했다. 서비스 전체의 트랜잭션 동기화를 제거해 PG 대기 중 연결을 잡을 가능성을 줄였다. 응답 누락, 진행 중, 예상 밖 취소를 분류하고 임시 DB 오류 로그의 상세값을 숨겼다. 중복 키 위반 로그에 원문 키가 없는 것을 확인했다. 누락 응답 분기의 자동 검증은 남아 있다.

## 세션 1의 실행 증거

Windows x64, JDK 17.0.12 도구 체인, Gradle 9.5.1, Spring Boot 4.2.1, PostgreSQL 17.12. 새 DB에서 Flyway V1·V2 적용, 같은 DB에서 새 앱 프로세스 기동 확인.

| 실행 | 관찰 |
|---|---|
| `.\gradlew.bat demo`와 PowerShell HTTP 요청 | 10,000원 주문에서 READY → CONFIRMING → UNKNOWN → PAID. 이력에 CLAIMED·RESPONSE_LOST·APPROVED가 순서대로 기록됨 |
| `.\gradlew.bat clean build` | BUILD SUCCESSFUL, 1분, 테스트 12건 통과, 실패·오류·건너뜀 0건 |
| [PaymentRecoveryTest](../src/test/java/dev/jjs/payment/PaymentRecoveryTest.java) | 11건, 15.523초. 동시 요청, 재조회, 보류·거절 및 늦은 응답 경합 |
| [PaymentRestartTest](../src/test/java/dev/jjs/payment/PaymentRestartTest.java) | 1건, 32.371초. 이력 INSERT 오류, 상태 롤백, JVM 종료와 재기동, 조회 복구 및 정상 승인 |
| 결함 주입 후 복원 | 모의 승인 요청을 한 번 더 기록했을 때 lostReplyRecoveredByLookupOnly가 기대 1, 실제 2로 실패. 원복 후 위 전체 빌드 통과 |
| 데모 수명 관리 | 강제 중단 후 남은 임시 DB를 PID와 포트 대조 후 종료했다. Enter로 종료하도록 수정하고 표준입력 개행으로 앱 연결 풀과 DB의 정상 종료 로그를 확인했다. |

테스트가 주입한 장애는 PG 승인 커밋 직후 예외와 가맹점 이벤트 쓰기 제약 위반이다. 실제 외부 네트워크 연결 단절과 디스크 장애는 검증하지 않았다. 재시작 전후에는 동일 DB와 기존 PG 원장을 유지했다. 90초 경과는 테스트에서 가맹점 작업 시작 시각을 2분 전으로 변경해 재현했다. 운영 코드의 시계는 주입 가능하다. 자동 테스트는 실행 JAR의 로컬 HTTP 서버를 사용하며 시작 포트를 Tomcat 로그에서 읽는다. 로그 형식 변경 시 테스트 도구도 확인한다.

## 기획서 필수 시나리오 누적 결과

| 번호 | 판정 | 검증 내용 |
|---|---|---|
| 1 | 통과 | 100원 변조와 소수 금액 거부, PG 호출 0 |
| 2 | 통과 | 없는 주문 404, 다른 키·타 주문 키 재사용 409, 기존 승인 유지 |
| 3 | 통과 | 10개 동시 시작, PG 쓰기를 막은 동안 9개 CONFIRMING. 승인 요청 1, 원장 1, PAID 이벤트 1 |
| 4 | 로컬 통과 | 브라우저 모의 인증 후 새로고침·최근 주문 재진입 시 APPROVED 1건 유지. 실제 토스 인증 후 동작은 미검증 |
| 5 | 통과 | 유실 직후 PG DONE과 로컬 UNKNOWN 대조. 승인 1, 조회 1, 최종 PAID |
| 6 | 통과 | 결과 저장 실패 503 및 CONFIRMING, 새 JVM에서 기존 ID 조회 후 기한 경과 시 PAID. 전체 PG 기록 CONFIRM 1, LOOKUP 1 |
| 7 | 통과 | PG 쓰기 잠금과 동시 시작 2건 중 중복 요청은 CANCELING. 잠금 해제 후 CANCELED. 완료 후 반복 취소와 재조회까지 PG CANCEL 1, CANCELED 이벤트 1 |
| 8 | 통과 | PG 취소 원장 DONE·10,000원·잔액 0과 가맹점 UNKNOWN 대조. 첫 조회 DONE만 관찰 → UNKNOWN, 중간 재취소 전송 0, 두 번째 조회 CANCELED. 합계 CANCEL 1, LOOKUP 2. 명시적 거절 시 원금 잔액 확인 후 PAID 복귀도 통과 |

## 남은 리스크

1. 처리권 커밋 직후 PG 호출 전 종료되면 조회로 종결되지 않을 수 있다. 승인 조회가 PG 쓰기보다 앞설 때 NOT_FOUND로 안전하게 보류하는 것까지 확인했다. 수동 조회에 의존하므로 사용자가 돌아오지 않으면 복구되지 않는다.
2. 최우선 외부 확인 항목은 실제 테스트 키 쌍, SDK에서 전달하는 일시불 0, 콜백 쿼리 보존, 취소 사유의 UUID 표식 보존이다. 누락 시 결제 요청을 막거나 UNKNOWN으로 남긴다. 토스 취소 거절만으로 재취소를 허용하지 않는다. 실거래 정보나 키가 남는 로그·스크린샷은 금지한다.
3. 동시 재조회 2건을 검증했다. 셋 이상이 연달아 보류를 기록하면 추가 DB 갱신도 경합해 다음 수동 조회가 필요할 수 있다. 토스 TLS 경로·물리 DB 전체 장애는 미검증이다. 스키마 격리는 DB 계정별 접근 제어를 대체하지 않는다. 로컬 단일 사용자 환경에서만 사용한다.

## 남은 작업과 재견적

4차 로컬 검증을 마쳐 기존 추정에서 해당 항목을 제외했다. Codex 병행 열은 사람이 직접 검토·조작·수정하는 예상 시간이며 계정·키 준비와 모델 실행 대기는 별도다. 세션 3·4의 사람 투입 시간과 사용량은 미측정이다.

| 순서와 완료 증거 | 단독 | Codex 병행 시 사람 |
|---|---:|---:|
| 3차 잔여. 실제 테스트 인증·거래 대조와 응답 차이 수정 | 2~5h | 1~3h |
| 5. 새 환경 재현, 독립 검토·수정과 최종 시연 기록 | 3~5h | 1~3h |
| **남은 합계** | **5~10h** | **2~6h** |

2026-12-18 KST 21:09:38 문서 확인 시작, 21:21:14 데모 종료 검증까지 11분 36초 경과. 문서 정리 포함 약 13분. 사용자의 실제 투입 시간과 세션별 토큰·크레딧은 미측정이다. 계정 공유 한도 비율로 환산하지 않았다. 첫 단계의 실행 시간을 전체 개발 속도로 외삽하지 않는다. 3단계 완료 후 외부 연동 재작업과 브라우저 확인 시간을 반영해 다시 산정한다.

세션 2의 실제 사람 투입 시간, 토큰·크레딧은 미측정이다. 위 빌드 시간은 자동 실행 기록이다.

## 4차 종료 시 작성한 프롬프트 (실행 완료)

> JJS Payment API 5차 검증을 진행해 주세요. 루트 기획서와 리뷰, README, docs/handoff.md의 4차 개발 인수인계 지침을 먼저 읽고 git status와 git log를 확인하세요. 기존 변경과 V1~V4를 보존하고 재현 순서대로 Java 44건과 JavaScript 6건을 검증하세요.
>
> 토스 결제창형 테스트 키가 서버 환경에 준비되었는지 값 노출 없이 확인하세요. 준비된 경우 전용 테스트 DB에서 10,000원 카드 일시불 인증, 새로고침·재진입, 조회·전액 취소와 개발자센터 대조를 진행하세요. 카드 인증은 사용자가 직접 처리하게 하세요. 작업 UUID 표식이 취소 이력에 보존되는지 확인하고 증거가 없으면 보류하세요. 키가 없으면 외부 미검증으로 기록하고 독립 작업을 계속하세요.
>
> 새 환경에서 재현 절차를 검토하고 4차의 경합·강제 종료 회귀 검증을 유지하세요. 특히 과거 취소 거절이 새 작업에 적용되지 않는지, 보류 중 재전송이 없는지 확인하세요. 장기 보류와 실제로 실패가 확정된 거래를 구분해 시연 기록을 남기세요. 자동 POST 재시도·실결제·공개 배포·인증 헤더·콜백 원문 기록은 금지합니다. 전체 검증 후 외부 미수행 항목과 남은 리스크를 README와 이 문서에 갱신하세요.
