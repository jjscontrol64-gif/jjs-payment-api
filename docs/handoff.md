# 2026-12-18 · 3차 개발 — 토스 테스트 어댑터와 결제 화면

[실행과 재현](../README.md) · [기획서](../jjs-payment-api-plan.md) · [리뷰](../jjs-payment-api-review.md) · [AI 개발 참고 자료](../ai-development-community-insights.md)

## 현재 기준

2차 개발 완료 시점의 기준은 [비공개 GitHub 저장소](https://github.com/jjscontrol64-gif/jjs-payment-api)의 `main` 첫 커밋이다. Gradle Wrapper·빌드 설정, `src/main`, `src/test`, README와 이 문서를 포함한다. 초기 기획·검토 문서와 별도 작업 중 추가된 학습 가이드도 원본으로 보존했다.

**세션 3에서 로컬 필수 8건을 검증했다.** 2차 기준 커밋은 `86bb159`다. 작업 시작 시 main과 origin/main이 일치했고 미커밋 변경은 없었다. 토스 테스트 키가 환경에 없어 실제 SDK 결제창, 카드 인증, 토스 API 호출과 개발자센터 대조는 미수행이다. 실결제·공개 배포는 하지 않았다.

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
3. 동시 재조회 둘의 경합과 PG 호출 직전 강제 종료는 미검증이다. 루프백 HTTP 중단을 재현했으나 토스 TLS 경로·물리 DB 전체 장애는 검증 범위 밖이다. 스키마 격리는 DB 계정별 접근 제어를 대체하지 않는다. 로컬 단일 사용자 환경에서만 사용한다.

## 남은 작업과 재견적

세션 3의 로컬 검증을 반영해 외부 테스트 거래 확인과 재작업을 분리했다. Codex 병행 열은 사람이 직접 검토·조작·수정하는 예상 시간이며 계정·키 준비와 모델 실행 대기는 별도다. 세션 3의 사람 투입 시간과 사용량은 미측정이다.

| 순서와 완료 증거 | 단독 | Codex 병행 시 사람 |
|---|---:|---:|
| 3차 잔여. 실제 테스트 인증·거래 대조와 응답 차이 수정 | 2~5h | 1~3h |
| 4. 호출 직전 종료·동시 재조회, 외부 PG 오류 매핑 보강 | 4~7h | 2~3h |
| 5. 새 환경 재현, 독립 검토·수정과 최종 시연 기록 | 3~5h | 1~3h |
| **남은 합계** | **9~17h** | **4~9h** |

2026-12-18 KST 21:09:38 문서 확인 시작, 21:21:14 데모 종료 검증까지 11분 36초 경과. 문서 정리 포함 약 13분. 사용자의 실제 투입 시간과 세션별 토큰·크레딧은 미측정이다. 계정 공유 한도 비율로 환산하지 않았다. 첫 단계의 실행 시간을 전체 개발 속도로 외삽하지 않는다. 3단계 완료 후 외부 연동 재작업과 브라우저 확인 시간을 반영해 다시 산정한다.

세션 2의 실제 사람 투입 시간, 토큰·크레딧은 미측정이다. 위 빌드 시간은 자동 실행 기록이다.

## 다음 세션 인수인계 프롬프트

> JJS Payment API 4차 개발을 진행해 주세요. 루트 기획서와 리뷰, README, docs/handoff.md를 먼저 읽고 git status와 git log를 확인하세요. 기존 변경과 V1~V4를 보존하세요. .\gradlew.bat clean build 29건과 node --test src/test/js/toss.test.mjs 3건을 재현하세요.
>
> 토스 결제창형 테스트 키가 서버 환경에 준비되었는지 값 노출 없이 확인하세요. 준비된 경우 전용 테스트 DB에서 10,000원 카드 일시불 인증, 새로고침·재진입, 조회·전액 취소와 개발자센터 대조를 진행하세요. 카드 인증은 사용자가 직접 처리하게 하세요. 작업 UUID 표식이 취소 이력에 보존되는지 확인하고 증거가 없으면 보류하세요. 키가 없으면 외부 미검증으로 기록하고 독립 작업을 계속하세요.
>
> PostgreSQL에서 두 재조회가 경합할 때 최종 이벤트가 한 건인지, 처리권 커밋 직후 PG 호출 전에 앱을 종료해도 승인·취소 재전송을 막는지 검증하세요. 외부 오류 분류와 장기 보류 안내를 보강하세요. 자동 POST 재시도·실결제·공개 배포·인증 헤더·콜백 원문 기록은 금지합니다. 전체 테스트와 문서 갱신 후 별도 요청이 있으면 커밋·푸시하세요.
