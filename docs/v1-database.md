# 결제 v1 프로젝트 등록부와 거래 소유권

2026-12-27 · [데이터 설계](../../jjs-platform-docs/architecture/payment-db-v1/README.md) · [인증](v1-security.md) · [주문 확인](../../jjs-platform-docs/contracts/order-verification-v1/README.md)

## 구현 전 인수 기준

| 사례 | 기대 결과 |
|---|---|
| 기본 mock 및 toss-test | 기존 스키마와 V1~V4 유지. v1 등록부·조회 핸들러 비활성 |
| 전용 DB에 최초 기동과 재기동 | payment_v1에 V5~V13 각각 한 번, 기존 DB에 v1 테이블 0개. 다른 DB·계정·혼합 프로필은 전용 마이그레이션 전 거부 |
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

**전액 취소.** 거부 사례에서는 결제·이력·명령·결과 이벤트 변경과 PG 요청이 모두 0건이어야 한다.

| 사례 | 기대 결과 |
|---|---|
| PAID 거래의 새 취소 | 프로젝트에 CANCEL과 취소 의도를 확인하고 처리권을 커밋한 뒤 PG 취소 1회. 200 CANCELED, 취소 이벤트 1건에 같은 의도 포함 |
| 로그인 시각이 없음·5분 초과·미래 | 403 REAUTHENTICATION_REQUIRED. 저장된 결과의 반복 조회와 재조회에는 요구하지 않음 |
| 같은 의도의 반복·동시 요청 | PG 취소 최대 1회, 저장된 결과 반환. 사유가 다르면 409 IDEMPOTENCY_CONFLICT |
| 서로 다른 의도의 동시 요청 | 한 요청만 처리권 확보. 나머지는 409, PG 취소 1회 |
| 타인·타 프로젝트·서비스 계정·취소 권한 회수 | 404. 인증 필터에서 권한이 없으면 403 |
| 프로젝트의 보류가 없거나 다른 의도 | 409 |
| 확정 거절 | 200 PAID와 CANCEL_REJECTED, 거절 이벤트 1건. 새 의도로만 다시 취소 가능 |
| 응답 유실, 원승인만 보이는 조회 | 202 UNKNOWN, 이벤트 0건. 조회로만 확정하며 취소를 다시 보내지 않음 |
| 처리권 저장 후 PG 호출 전 종료 | 고객 재조회로는 재전송 0건. 조회에 원승인만 보이므로 UNKNOWN 유지. 복구 작업의 [재전송](#취소-자동-재전송)은 아래 기준을 따른다 |

**자동 조회.** 고객 요청 없이 실행된다. 취소 재전송을 끈 상태에서는 모든 사례의 PG 승인·취소 추가 요청이 0건이고 결과 이벤트는 최대 1건이다.

| 사례 | 기대 결과 |
|---|---|
| 처리 기한 전 | 조회 0회 |
| 승인·취소 응답 유실 | 조회로 PAID 또는 CANCELED 확정. 프로젝트 주문 확인도 호출하지 않음 |
| 취소 후 원승인만 조회 | UNKNOWN 유지, 다음 간격에 다시 조회 |
| 처리권 저장 직후 종료된 승인 | 미발견이면 UNKNOWN 유지. PG가 EXPIRED·ABORTED를 반환하면 FAILED와 거절 이벤트 1건 |
| 처리권 저장 직후 종료된 취소 | 계속 보류하고 경보 1회. 거절로 종결하지 않음 |
| 여러 서버의 동시 실행, 고객 재조회와 겹침 | 확정 1회. 여러 서버가 같은 차례에 하는 조회는 1회 |
| 조회 중 종료 | 처리권 120초가 지나면 이어서 조회. 이전 처리권으로 일정을 바꿀 수 없음 |
| 회원·프로젝트 정지 | 이미 시작한 거래는 계속 확정 |
| 한 거래의 결제 키 복호화·저장 실패 | 다른 거래는 계속 처리. 해당 거래는 다음 간격에 다시 조회 |
| PG 호출 제한 | 그 회차를 멈추고 남은 거래는 다음 회차에 처리 |

**취소 자동 재전송.** 별도로 켠 경우에만 실행한다. 모든 사례에서 PG 승인 추가 요청은 0건, 실제 취소와 결과 이벤트는 각각 최대 1건이다.

| 사례 | 기대 결과 |
|---|---|
| 첫 조회에 원승인만 보임 | 재전송 0회. 다음 조회까지 기다림 |
| 두 번째 조회에도 원승인만 보임 | 재전송 기록을 커밋한 뒤 처음과 같은 작업 번호·결제 키·사유로 1회 전송. 완전한 응답이면 바로 확정 |
| 원래 취소가 이미 성공했거나 멈췄던 서버가 뒤늦게 전송 | 실제 취소 1건, 취소 이벤트 1건 |
| 재전송 응답도 유실 | 곧바로 한 번 조회해 확정하거나 다음 차례로 넘김 |
| 재전송 기록 직후 종료 | 그 횟수를 쓴 것으로 계산하고 처리권이 만료되면 남은 횟수 안에서 이어감 |
| 일시 오류 반복 | 3회에서 멈추고 조회만 계속. 경보 1회 |
| 확정 거절 | CANCEL_REJECTED와 거절 이벤트 1건, 추가 전송 0회 |
| 처리 시작 14일 경과, PG 자격 증명 참조 변경, V11 이전 취소 | 재전송 0회. 조회와 경보는 계속 |
| 부분 취소, 다른 작업의 취소, 금액·주문번호 불일치, 미발견 | 재전송 0회 |
| 미확정 승인 | 재전송 0회 |
| 처리권을 잃었거나 조회 중 고객 재조회로 확정됨 | 재전송 0회 |
| 재전송 기록 저장 실패, 사유 복호화 실패 | 재전송 0회. 다른 거래는 계속 처리 |
| 취소 확정 | 암호화한 취소 사유 삭제 |

**담당자 종결.** 별도로 켠 경우에만 관리 경로를 연다. 모든 사례에서 PG 승인·취소 요청은 0건이다. 거부하면 결제 상태·이력·이벤트가 그대로다.

| 사례 | 기대 결과 |
|---|---|
| 고객·서비스 계정, 배정되지 않았거나 해제된 담당자, MFA 등급 부족 | 403, PG 조회 0회 |
| 로그인한 지 5분 초과, auth_time 없음 | 403 REAUTHENTICATION_REQUIRED, PG 조회 0회 |
| 다른 프로젝트의 거래, 없는 작업 번호 | 같은 404 |
| 처리 시작 후 승인 40분, 취소 15분 이내 | 409 TOO_EARLY, PG 조회 0회 |
| 승인이 두 번의 확인에서 모두 없음 | 첫 확인은 202와 Retry-After. 5분 이상 지난 두 번째 확인 뒤 FAILED, 거절 이벤트 1건 |
| 두 확인 사이에 실패한 확인이나 PG의 진행 중 응답이 있음 | 5분을 다시 기다림 |
| 아는 정상 거래를 찾지 못함, 정상 거래 자체가 없음, 거래 목록이 불완전함 | 409 REFERENCE_FAILED. 키나 환경이 틀려도 미발견이 나오기 때문 |
| 다른 결제 키로 같은 주문이 있음, 거래 목록에 있음, 금액 불일치, 승인 후 취소됨 | 409 NOT_CLOSABLE. 한 번이라도 보였으면 이후에도 거부하고 PG에 문의 |
| 확인 중 DONE 또는 EXPIRED 발견 | 409 RESULT_AVAILABLE. 자동 조회가 곧바로 확정 |
| 처리 시작 뒤 PG 자격 증명 참조 변경, V12 이전 승인 | 409 CREDENTIAL_CHANGED |
| 다른 작업으로 전액 취소됨 | 확인 1회 뒤 CANCELED, 취소 이벤트 1건에 원래 의도 포함 |
| 원승인 그대로, 부분 취소, 금액·주문번호·결제 키·통화 불일치 | 409 NOT_CLOSABLE |
| 확인 중 상태 변경, 담당자 해제 | 409 STATE_CONFLICT, 403. 종결하지 않음 |
| 담당자 여러 명, 고객 재조회, 자동 조회가 겹침 | 확정 1회, 이벤트 1건. 늦은 담당자는 저장된 결과를 받음 |
| 이벤트 저장 실패 | 종결 기록·상태·이력을 모두 되돌리고 503 |
| 종결 24시간 뒤 | 한 번 더 조회. 답을 얻지 못하면 1시간마다 반복하고 세 번째에 경보 |
| 확정된 결과와 다른 PG 결과가 늦게 도착 | 상태와 이벤트는 그대로. 모순 기록과 경보 1회 |

## 실행 경계

기본값은 비활성이다. 기존 [mock과 toss-test 설정](../README.md#기존-db로-앱-실행), V1·V3 공통 경로, V2·V4 mock 경로 및 기존 이력을 보존한다. v1은 명시적으로 활성화한 로컬 앱에서 mock이나 toss-test 중 하나의 프로필로만 시작한다. 기존 mock API와 v1은 각각 다른 DB와 계정으로 실행한다. 기존 거래에 프로젝트나 회원을 추정해 넣지 않는다.

[기동 검사](../src/main/java/dev/jjs/payment/v1/V1Database.java)는 별도 DataSource로 전용 DB와 로그인 계정을 확인한다. 전용 [V5](../src/main/resources/db/payment-v1/V5__project_registry_and_owned_payments.sql)는 payment_v1 스키마와 그 안의 독립 flyway_schema_history를 사용한다. 신규 이력의 첫 버전은 5다. 기존 DB에서 4 다음에 실행하는 방식은 지원하지 않는다. [Flyway 탐색 경로](https://documentation.red-gate.com/flyway/reference/configuration/flyway-locations-setting)와 [PostgreSQL 스키마](https://www.postgresql.org/docs/17/ddl-schemas.html)를 참고한다.

- 전용 빈 DB 이름은 jjs_payment_v1이다. 소유자 jjs_v1_owner, 조회자 jjs_v1_reader, 생성자 jjs_v1_creator, 승인자 jjs_v1_approver, 취소자 jjs_v1_canceler, 전송자 jjs_v1_deliverer, 복구자 jjs_v1_recoverer, 종결자 jjs_v1_closer, 알림자 jjs_v1_alerter를 분리한다. V6~V13이 기능별 권한을 부여하므로 **아홉 계정 모두 마이그레이션 전에 만들어야 한다**. 생성이나 승인 기능을 끄더라도 같다. 사용하는 계정은 로그인 가능해야 하고 슈퍼유저·역할 생성·DB 생성·복제·RLS 우회 권한을 부여하지 않는다. 조회자·생성자·승인자·취소자·전송자·복구자·종결자·알림자에게 소유자 또는 전체 데이터 읽기·쓰기 역할을 상속하지 않는다.
- V5는 프로젝트·클라이언트·scope·상점·회원 연결과 거래를 만들고, 거래와 현재 작업의 상호 참조에 필요한 명령·시도·이력·결과 대기까지 함께 생성한다. 조회 계정에는 스키마 사용과 조회에 필요한 테이블·열의 SELECT만 부여한다. 결제 키, 멱등 검증값, 원본 이력은 조회할 수 없다. [PostgreSQL 권한](https://www.postgresql.org/docs/17/ddl-priv.html)
- 이미 공개한 V5는 수정하지 않고 [V6](../src/main/resources/db/payment-v1/V6__payment_creation_access.sql)에서 생성자 권한만 추가한다. 생성자는 회원 연결·READY 결제·명령·이력을 추가할 수 있다. 수정과 삭제, PG 키 열, 결제 시도 연결, 결과 이벤트 추가 권한은 없다. 따라서 이 계정만으로 승인이나 취소 처리권을 얻을 수 없다.
- [V7](../src/main/resources/db/payment-v1/V7__payment_approval_access.sql)은 암호화한 결제 키 테이블과 승인자 권한을 추가한다. 승인자는 시도 발급·소비, 승인 명령, 상태·이력·결과 이벤트 저장만 할 수 있다. 결제를 새로 만들거나 금액·소유자·상점·등록부를 바꿀 수 없다. 등록 행의 잠금에는 수정 권한이 필요하므로 소유자 권한으로 실행되는 hold_access 함수로만 잠근다.
- [V9](../src/main/resources/db/payment-v1/V9__payment_cancellation.sql)는 취소 명령에 프로젝트가 발급한 취소 의도 UUID를 저장하고 취소자 권한을 추가한다. 의도는 취소 명령에만 있고 바꿀 수 없다. 취소자는 취소 명령과 상태·이력·결과 이벤트만 저장한다. 승인자는 취소 명령을 만들 수 없다. 전송 뷰는 네 종류의 결과를 모두 내보낸다.
- [V10](../src/main/resources/db/payment-v1/V10__lookup_recovery.sql)은 조회 일정 lookups와 조회 기록 lookup_history, 복구자 권한을 추가한다. 복구자는 이미 시작한 명령의 결과와 이력·이벤트만 저장한다. 명령을 만들거나 현재 작업을 바꿀 수 없으므로 승인·취소 처리권을 얻을 수 없다.
- [V11](../src/main/resources/db/payment-v1/V11__cancel_resend.sql)은 취소를 똑같이 다시 보내는 데 필요한 cancel_requests와 재전송 기록 cancel_resends를 추가한다. 새 계정은 없다. 취소자는 처리권과 함께 암호화한 사유와 PG 자격 증명 참조를 저장하고 다시 읽거나 바꿀 수 없다. 복구자는 재전송 횟수와 결과 코드만 저장하며 DB가 3회를 넘지 못하게 막는다. 취소가 확정되면 트리거가 같은 트랜잭션에서 사유를 지운다.
- [V12](../src/main/resources/db/payment-v1/V12__operator_closure.sql)는 담당자 클라이언트 용도 OPERATOR와 담당자 배정 operators, 확인 기록 closure_checks, 종결 기록 closures, 재조회 일정 closure_rechecks, 모순 기록 contradictions를 추가한다. 승인 명령에는 처리권을 얻을 때의 PG 자격 증명 참조를 저장한다. 종결자는 종결 기록이 있는 명령만 그 기록과 같은 결과로 끝낼 수 있고 트리거가 이를 검사한다. 명령을 만들거나 금액·소유자를 바꿀 수 없고, 저장한 확인과 종결 기록도 고칠 수 없다.
- [V13](../src/main/resources/db/payment-v1/V13__payment_alerts.sql)은 지금 사람이 알아야 할 거래를 계산하는 뷰 alert_conditions와 알림 alerts, 묶인 거래 alert_items, 전송 기록 alert_notices, 확인 기록 alert_acknowledgements를 추가한다. 알림자는 이 뷰만 읽고 알림 테이블에만 쓴다. **결제 테이블을 직접 읽거나 바꿀 수 없다.** 뷰에는 주문번호, 회원, 금액, 결제 키, 취소 사유가 없다.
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
| payments.v1.cancellation.enabled | 기본 false. true일 때만 POST /v1/payments/{id}/cancel을 연다. 재조회로 복구해야 하므로 승인 기능이 꺼져 있으면 기동을 거부한다 |
| payments.v1.database.canceler-password | 취소 기능을 켤 때 필수인 취소자 비밀값 |
| payments.v1.cancellation.max-auth-age | 새 취소에 허용하는 로그인 경과 시간. 기본 5분 |
| payments.v1.delivery.enabled | 기본 false. 전용 DB 모드에서 true일 때만 전송을 시작한다 |
| payments.v1.database.deliverer-password | 전송 기능을 켤 때 필수인 전송자 비밀값 |
| payments.v1.delivery.targets.[프로젝트 ID] | url, client, audience, credential-ref, secret. 주문 확인과 별개다 |
| payments.v1.recovery.enabled | 기본 false. true일 때만 자동 조회를 시작한다. 결제 키를 열어야 하므로 승인 기능이 꺼져 있으면 기동을 거부한다 |
| payments.v1.database.recoverer-password | 자동 조회를 켤 때 필수인 복구자 비밀값 |
| payments.v1.recovery.resend-cancellations | 기본 false. 자동 조회와 함께 true일 때만 취소를 다시 보낸다. 끄면 조회는 계속한다 |
| payments.v1.closure.enabled | 기본 false. true일 때만 담당자 종결 경로를 연다. 승인과 자동 조회가 꺼져 있으면 기동을 거부한다 |
| payments.v1.closure.max-auth-age | 종결에 허용하는 로그인 경과 시간. 기본 5분 |
| payments.v1.database.closer-password | 종결 기능을 켤 때 필수인 종결자 비밀값 |
| payments.v1.security.operator-acr | 종결 기능을 켤 때 필수. 담당자 토큰의 acr이 이 값과 정확히 같아야 한다. Keycloak이 등급 설정 없이 넣는 0과 1은 거부한다 |
| payments.v1.alerts.enabled | 기본 false. 전용 DB 모드에서 true일 때만 알림을 시작한다. 자동 조회나 전송이 꺼져 있어도 켤 수 있다 |
| payments.v1.database.alerter-password | 알림을 켤 때 필수인 알림자 비밀값 |
| payments.v1.alerts.url, signal-url | 알림과 정상 신호를 받을 서로 다른 주소. **127.0.0.1이 아니면 기동을 거부한다.** 주소 자체가 비밀값이 될 수 있으므로 로그에 남기지 않는다 |
| payments.v1.alerts.every | 확인 간격. 기본 1분, 1초~2분 |
| payments.v1.database.approver-password | 승인 기능을 켤 때 필수인 승인자 비밀값 |
| payments.v1.approval.digest-secret, key-secret | 각각 32바이트 난수의 Base64이며 서로 달라야 한다. 앞의 값은 시도·멱등 키·요청 내용의 HMAC, 뒤의 값은 결제 키의 AES-GCM 암호화에 쓴다. 교체는 아직 지원하지 않는다. 뒤의 값은 미확정 취소의 사유도 암호화한다. key-secret을 잃으면 미확정 거래를 조회하거나 취소를 다시 보낼 수 없다 |
| payments.v1.approval.attempt-ttl | 시도 유효 시간. 기본 10분은 로컬 시험을 위해 정한 값이며 계약 검토에서 확정한다 |
| payments.stale-after | 처리 중 거래를 재조회할 수 있을 때까지의 시간. 자동 조회의 첫 시각도 정한다. 기존 앱과 같은 값을 쓴다 |
| payments.v1.security.enabled, issuer, secret | [인증 설정](v1-security.md#인증-설정). DB 모드에서는 정적 clients 매핑을 함께 설정할 수 없다 |
| payments.v1.orders.[프로젝트 ID] | url, client, audience, credential-ref, secret을 프로젝트별로 지정한다. 등록부와 동일한 대소문자를 사용한다. 비밀값은 DB에 저장하지 않는다 |

1. projects에 소유 조직과 HTTPS 확인·복귀·수신 주소를 비활성으로 등록한다. clients의 (issuer, azp)는 전체에서 유일하다. 고객은 CUSTOMER와 payments:read, 결제를 만들려면 payments:create, 시도 발급과 승인에는 payments:confirm, 취소에는 payments:cancel, 재조회에는 payments:reconcile도 필요하다. 이벤트 복구에는 WORKER와 payment-events:read 및 정확한 worker_subject가 필요하다. 두 용도의 audience는 payment-api다.
2. 주문 확인용 ORDER_CHECK는 해당 프로젝트에서 하나만 활성화한다. 별도 대상, orders:verify, credential_ref를 사용한다. 신규용 상점은 한 개만 지정하고 과거 결제의 상점과 소유자는 고정한다. 회원 재가입은 새 member_ref를 사용한다. 프로젝트 등록 변경 시 revision을 올린다.
3. [인증 필터](../src/main/java/dev/jjs/payment/security/PaymentAuthentication.java)는 서명과 온라인 상태를 확인한 뒤 [등록부](../src/main/java/dev/jjs/payment/v1/V1Store.java)에서 활성 프로젝트·클라이언트·용도·scope를 요청마다 조회한다. 미등록·회수 시 403, DB 확인 실패 시 503이다. 정적 매핑을 재사용하지 않는다.
4. [고객 조회](../src/main/java/dev/jjs/payment/v1/V1Reads.java)는 project_id, issuer, subject, payment_id가 일치하는 거래를 찾은 뒤 해당 member_ref와 원거래 값으로 [주문 확인](../src/main/java/dev/jjs/payment/v1/OrderReadVerifier.java)을 요청한다. DB와 설정의 호출 계정·대상·주소·비밀 참조가 일치해야 한다. 고객 토큰을 전달하지 않는다. 고정 발급자의 전용 Client Credentials로 READ만 요청한다. 응답의 상관 ID·작업·주문·결제·버전·금액·통화를 대조하고 DB 권한과 거래를 다시 읽는다. 허용 동작 목록 allowedActions는 비워 둔다. 회원·주문 상태까지 반영한 목록은 아직 정하지 않았다. 프로젝트는 이 값으로 버튼을 결정하지 않는다.
5. 이벤트는 프로젝트와 worker 주체·권한을 대조해 해당 프로젝트의 eventId 하나만 반환한다. 고객·다른 프로젝트에 원장을 노출하지 않는다. 두 GET 모두 PG를 호출하지 않는다.
6. [결제 생성](../src/main/java/dev/jjs/payment/v1/V1Creation.java)은 기존 거래 확인, 프로젝트 주문 확인, 저장 순으로 진행한다. 프로젝트 응답을 기다리는 동안 DB 연결을 잡지 않는다. [저장](../src/main/java/dev/jjs/payment/v1/CreationStore.java) 직전에 등록부와 거래를 다시 읽어 확인 전과 같을 때만 회원 연결·결제·명령·이력을 한 트랜잭션으로 커밋한다. 경합에서 지면 권한 확인부터 다시 시작하며 최대 3회 시도한다. PG는 호출하지 않는다.
7. [시도와 승인](../src/main/java/dev/jjs/payment/v1/V1Approval.java)은 프로젝트에 ATTEMPT 또는 CONFIRM으로 확인한 뒤 [저장소](../src/main/java/dev/jjs/payment/v1/ApprovalStore.java)에서 등록 행과 결제 행을 잠그고 확인 전 내용과 다시 대조한다. 시도 소비, 승인 명령, 암호화한 결제 키, CONFIRMING 상태와 이력을 함께 커밋한다. **그다음 잠금 없이 모의 PG에 승인을 한 번만 요청한다.** 처리권 저장까지는 다시 시도할 수 있지만 PG 요청은 재시도 범위 밖이다. 현재는 상점의 provider가 MOCK일 때만 진행한다.
8. PG 결과는 처리권을 얻은 명령 ID로 저장한다. 확정이면 상태·이력·결과 이벤트를 함께 커밋한다. 응답이 없거나 주문번호·결제 키·금액이 다르면 UNKNOWN으로 두고 202와 Retry-After를 반환한다. 재조회는 저장한 결제 키로 PG 조회만 수행한다. 결과를 저장한 뒤 고객 권한이 사라졌다면 응답은 404지만 저장한 결과와 이벤트는 유지한다.
9. [취소](../src/main/java/dev/jjs/payment/v1/V1Cancellation.java)는 Idempotency-Key로 받은 의도를 프로젝트에 CANCEL로 확인하고, 처리권을 얻기 직전에 서명된 auth_time을 검사한다. [저장소](../src/main/java/dev/jjs/payment/v1/CancellationStore.java)에서 등록 행과 결제 행을 잠근 뒤 취소 명령과 CANCELING 상태, 이력을 커밋하고 PG에 취소를 한 번만 요청한다. 고객의 재조회는 미확정 취소도 조회만 한다. 취소 사유는 HMAC으로 비교한다. 재전송에 쓸 사유는 암호화해 저장하고 확정되면 지운다. 원문은 저장하지 않는다.

루프백 HTTP 발급자는 임시 Keycloak 인증 시험용이다. 주문 확인 계약은 customerIssuer와 주문 서버 모두 HTTPS를 요구한다. 로컬 HTTP 발급자, 누락된 전용 설정, 인증 장애 또는 불일치한 주문 확인 응답으로 고객 거래를 반환하지 않는다. [GAME·SHOP 통합 시험](../../jjs-platform-samples/README.md#검증)은 별도 HTTPS 발급자와 [결제 서버 준비 코드](../verification/sample_fixture.py)를 사용한다. 등록부만 넣고 결제 0건에서 시작해 두 샘플의 주문을 실제로 등록한다.

## 결과 전송과 복구

1. V8 적용 전에 jjs_v1_deliverer를 독립 로그인 역할로 준비한다. 기존 DB에도 필요하다. [V8](../src/main/resources/db/payment-v1/V8__result_delivery.sql)은 허용된 대상과 승인 결과만 보이는 뷰, deliveries, delivery_history를 추가한다. 전송자는 결제·PG 키·원본 이벤트를 수정할 수 없다.
2. 등록부에 프로젝트별 DELIVERY 클라이언트와 payment-events:deliver를 연결한다. payments.v1.delivery.targets의 프로젝트 키별 url, client, audience, credentialRef가 등록부와 일치해야 한다. 별도의 secret과 payments.v1.database.deliverer-password는 런타임에 주입한다. [임시 설정 예제](../verification/sample_fixture.py)는 매번 새 자격 증명을 만든다.
3. 수신자와 worker를 먼저 준비한 뒤 payments.v1.delivery.enabled=true와 프로젝트 delivery_enabled를 켠다. 기본값은 꺼짐이다. **기존 미전송 결과도 대상**이므로 활성화 전 해당 주문 원장과 대상 주소를 확인한다. 생성·승인 설정과 별개로 동작한다.
4. [전송기](../src/main/java/dev/jjs/payment/v1/ResultDelivery.java)는 60초 처리권을 커밋한 뒤 토큰을 발급받고 등록 정보를 재확인한다. 외부 응답을 기다리는 동안 DB 연결을 점유하지 않는다. 만료된 처리권은 새 작업을 덮어쓸 수 없다. 중단된 전송도 시도 횟수에 포함한다.
5. 202·204는 완료다. 연결 장애·401·429·5xx는 10초, 30초, 1분, 5분, 15분, 30분, 1시간, 3시간, 6시간에 최대 10%를 더해 재시도한다. 매번 새 토큰을 사용한다. 최초 포함 10회 실패하거나 다른 응답을 받으면 격리하고 경고를 기록한다. 대상이 비활성화되면 새 전송을 멈춘다. 이미 시작한 HTTP 요청은 완료될 수 있다.

격리 원인과 해당 프로젝트의 수신·지급 원장을 확인한다. 원인 해결 뒤 PowerShell의 $eventId에 격리된 이벤트 UUID를 지정하고 결제 저장소 루트에서 로컬 전용 DB 소유자로 다음 명령을 실행한다. 접속 정보는 로컬 인증 설정에서 제공한다. 격리 상태에서만 한 행이 반환되며, 세션 사용자와 시각이 MANUAL_REQUEUE 이력에 남는다. 재개 시 같은 eventId로 새 전송 주기를 시작한다. PG 승인과 결제 이력은 바뀌지 않는다.

```powershell
psql -X -h 127.0.0.1 -p 15432 -U jjs_v1_owner -d jjs_payment_v1 -v ON_ERROR_STOP=1 -v "event_id=$eventId" -f verification/redeliver.sql
```

중지하려면 전송 설정을 끄고 대기·격리 행과 원본 이벤트를 보존한다. 202 이후 누락 복구는 프로젝트 worker가 GET /v1/payments/{id}/events/{sequence}로 처리한다. 기존 GET /v1/events/{eventId}도 유지한다.

## 자동 조회

[복구 작업](../src/main/java/dev/jjs/payment/v1/LookupRecovery.java)은 5초마다 실행되며 조회할 차례가 된 거래를 최대 20건 처리한다. 아래의 취소 재전송을 켜지 않으면 **PG에는 조회만 요청한다.**

1. 처리 시작 후 90초가 지난 미확정 명령을 lookups에 등록하고 조회한다. 풀리지 않으면 처리 시작 기준 약 2분, 5분, 15분, 40분에 조회하고 이후 6시간마다 반복한다. 간격마다 최대 10%를 더한다. 끝나는 횟수는 정해 두지 않았다.
2. 120초 처리권을 커밋한 뒤 DB 연결 없이 PG를 조회한다. 고객 재조회와 같은 판정과 저장 코드를 쓴다. 결과가 나오면 상태·이력·이벤트를 함께 저장하고 V8 전송기가 프로젝트에 알린다.
3. 조회마다 결과 코드와 추적 ID를 lookup_history에 남긴다. 같은 미확정 응답이 반복돼도 결제 이력은 늘리지 않는다.
4. 승인은 40분, 취소는 15분이 지나도 풀리지 않으면 경고 로그를 한 번 남기고 lookups.alerted_at에 시각을 저장한다. 끝나지 않는 거래는 [담당자가 종결](#담당자-종결)한다. 사람에게 알리는 일은 [결제 알림](#결제-알림)이 따로 한다.

적용할 때는 jjs_v1_recoverer를 먼저 만들고 V10을 적용한 뒤 payments.v1.recovery.enabled를 켠다. 켜는 즉시 **기존 미확정 거래도 조회 대상**이 된다. 끄면 새 조회가 멈추고 일정과 기록은 남는다. 고객 재조회는 이 설정과 별개로 동작한다. 현재는 상점의 provider가 MOCK인 거래만 조회한다.

확인이 필요한 거래는 로컬 전용 DB 소유자로 조회한다.

```sql
SELECT l.command_id, b.action, b.started_at, l.attempts, l.due_at, l.alerted_at
FROM payment_v1.lookups l JOIN payment_v1.commands b USING (command_id)
WHERE b.finished_at IS NULL ORDER BY b.started_at;
```

## 취소 자동 재전송

같은 복구 작업이 실행한다. 두 번째 조회부터 원승인이 전액 그대로이고 취소 내역이 없으면 **처음과 똑같은 취소 요청을 다시 보낸다.** 처리 시작 기준 약 2분, 5분, 15분에 최대 3회다. 승인은 다시 보내지 않는다.

1. 조회가 끝난 뒤 한 문장으로 조건을 다시 확인하고 재전송 기록을 커밋한다. 현재 처리권을 갖고 있고, 아직 확정되지 않았고, 처리 시작 14일 이내이고, 상점의 credential_ref가 처음과 같고, 재전송이 3회 미만이어야 한다. 이때 처리권을 120초 연장한다.
2. 저장해 둔 사유를 복호화해 원래 명령 ID로 PG에 취소를 요청한다. 멱등 키가 같으므로 PG는 이미 처리한 취소를 다시 실행하지 않는다. DB 연결과 잠금은 잡지 않는다.
3. 응답이 분명하면 확정하고, 불분명하면 곧바로 한 번 조회한다. 호출 제한 응답이면 조회하지 않고 그 회차를 멈춘다. 결과 코드는 cancel_resends에, 상태·이력·이벤트는 기존 경로에 저장한다.
4. 3회 뒤에도 풀리지 않으면 조회와 경보만 남는다. PG에 문의한다.

적용 순서는 V11, 앱, payments.v1.recovery.resend-cancellations다. 결제 API와 결과 이벤트 형식은 그대로여서 프로젝트를 바꿀 필요가 없다. V11 전에 시작한 취소와 V11 적용 뒤 이전 앱이 시작한 취소에는 기록이 없으므로 재전송하지 않는다. 문제가 생기면 이 설정만 꺼도 조회는 계속된다.

**PG API 키를 교체할 때는 credential_ref도 반드시 바꾼다.** 참조를 그대로 두고 비밀값만 바꾸면 이 검사가 교체를 알 수 없고, PG는 같은 작업 번호를 새 요청으로 볼 수 있다. 전액 취소라 이중 환불은 잔액이 막지만 결과를 원래 요청과 연결하지 못할 수 있다. 현재는 모의 PG만 사용하며 실제 키는 연결하지 않았다.

```sql
SELECT s.command_id, s.number, s.result_code, s.recorded_at, b.status
FROM payment_v1.cancel_resends s JOIN payment_v1.commands b USING (command_id)
ORDER BY s.recorded_at DESC;
```

## 담당자 종결

자동 조회와 재전송으로 끝나지 않는 거래를 담당자 한 명이 끝내는 관리 경로다. **담당자는 작업 번호와 사유 코드만 보낸다. 종결할 수 있는지는 [서버](../src/main/java/dev/jjs/payment/v1/V1Closure.java)가 PG 조회 결과로 판단하며 PG에는 쓰지 않는다.**

```http
POST /v1/operations/commands/{commandId}/close
{"reasonCode":"ALERT_REVIEW"}
```

작업 번호는 자동 조회의 경고 로그와 위 조회문에 나온다. 사유 코드는 ALERT_REVIEW, CUSTOMER_REQUEST, PG_INQUIRY 중 하나다. 응답은 paymentId, commandId, action, status, closedByOperator다. 200은 확정, 202는 Retry-After초 뒤에 같은 요청을 한 번 더 보내라는 뜻이다.

1. 담당자 권한, MFA 등급, 5분 이내 로그인, 프로젝트 배정을 확인한다. 이미 끝난 거래면 저장된 결과를 돌려준다.
2. DB 연결 없이 [PG 근거](../src/main/java/dev/jjs/payment/v1/PgEvidence.java)를 모은다. 승인은 결제 키와 주문번호로 조회하고, 같은 상점과 같은 키로 승인한 최근 정상 거래를 함께 조회한다. 이어서 그 정상 거래까지 포함하는 기간의 거래 목록을 확인한다. 취소는 결제 키로 한 번 조회한다.
3. 결과가 무엇이든 closure_checks에 먼저 남긴다. 합격 여부는 DB가 결과 코드로 계산한다.
4. 등록 행과 결제 행을 잠그고 모든 조건을 다시 검사한 뒤 종결 기록·상태·이력·이벤트·재조회 일정을 함께 커밋한다. 승인은 FAILED와 CLOSED_NOT_FOUND, 취소는 CANCELED와 CLOSED_CANCELED로 남는다. 경고 로그를 한 번 남긴다.
5. 24시간 뒤 [복구 작업](../src/main/java/dev/jjs/payment/v1/LookupRecovery.java)이 같은 방법으로 다시 확인한다. 결과가 다르면 contradictions에 남기고 경고한다. **상태를 되돌리거나 환불하지 않으므로 사람이 판단해야 한다.**

모순 기록은 종결한 거래에만 쓰지 않는다. 이미 확정된 거래에 다른 확정 결과가 늦게 도착하면 어느 경로에서든 남긴다. 이전에는 기록 없이 버렸다.

적용 순서는 jjs_v1_closer 생성, V12, 앱, 담당자 등록, payments.v1.closure.enabled다. 담당자는 프로젝트마다 OPERATOR 클라이언트와 payments:close, operators 행으로 등록하며 등록 API는 없다. 결제 API와 이벤트 형식은 그대로여서 프로젝트를 바꿀 필요가 없다. 프로젝트 등록을 끄면 그 프로젝트의 종결도 막힌다. V12 전에 시작한 승인과 V12 적용 뒤 이전 앱이 시작한 승인에는 자격 증명 참조가 없으므로 종결할 수 없다.

```sql
SELECT c.command_id, c.outcome, c.reason_code, c.closed_at, r.finished_at AS rechecked_at, r.result_code, x.seen_code
FROM payment_v1.closures c JOIN payment_v1.closure_rechecks r USING (command_id)
LEFT JOIN payment_v1.contradictions x USING (command_id) ORDER BY c.closed_at DESC;
```

**아직 실제 담당자에게 열 수 없다.** Keycloak의 MFA 단계와 등급 설정은 일회용 시험 realm에만 있다. 담당자 화면과 관리 경로의 별도 네트워크 제한은 없다. 토스 연결에는 주문번호 조회와 거래 목록이 없어 종결 기능을 켤 수 없다. 로컬 모의 PG에서만 쓴다.

## 토스 테스트 연결

기본값은 모의 PG다. v1을 toss-test 프로필로 시작하면 승인, 결제 키 조회, 전액 취소를 토스 테스트 서버로 보낸다. 범위와 실패 조건은 [토스 연결 범위](../../jjs-platform-docs/architecture/toss-v1-connection.md)에 있다.

- **상점 일치** — 연결된 [PG](../src/main/java/dev/jjs/payment/PaymentGateway.java)와 거래의 상점이 다르면 시도, 승인, 취소, 재조회를 503으로 거부하고 자동 조회 대상에서도 뺀다. 상점을 등록할 때 merchant_accounts.provider를 TOSS로 넣는다.
- **키** — test_gck_와 test_gsk_가 아니면 시작하지 않는다. 시도 응답에는 브라우저용 클라이언트 키만 들어간다. 토스 주소를 바꾸는 설정은 없다.
- **제외한 기능** — 토스에서는 담당자 종결이나 취소 자동 재전송을 켜면 시작을 거부한다. 결제창형 키로는 주문번호 조회를 할 수 없고, 60초 호출 두 번은 조회 처리권 120초를 넘길 수 있다.
- **끝낼 수 없는 거래** — 승인 응답을 잃고 조회도 미발견이면 UNKNOWN에 남는다. 승인을 다시 보내거나 실패로 바꾸지 않는다.

DB 마이그레이션, 결제 API와 이벤트 형식은 바뀌지 않는다. 되돌리려면 mock 프로필로 시작한다. 두 프로필이 같은 v1 DB를 써도 서로의 거래를 PG로 보내지 않지만, 일회용 DB를 따로 쓰는 것을 기본으로 한다.

## 결제 알림

[알림 작업](../src/main/java/dev/jjs/payment/v1/PaymentAlerts.java)은 1분마다 DB의 현재 상태와 이미 알린 내용을 비교한다. 상황과 시점, 실패 조건은 [결제 알림 범위](../../jjs-platform-docs/architecture/payment-alerts.md)에 있다. **PG를 호출하지 않고 결제, 조회, 전송 상태를 바꾸지 않는다.** 지금은 로컬 시험용 수신기에만 보낸다.

1. 한 번에 한 서버만 비교한다. 같은 상황과 프로젝트는 알림 하나로 묶고, 보낼 통지는 알림마다 하나만 둔다.
2. 60초 처리권과 시도 횟수를 커밋한 뒤 보낸다. 보낸 직후 종료되면 같은 번호와 순번으로 한 번 더 갈 수 있다. 실패하면 10초, 30초, 1분, 5분, 15분 뒤 다시 보내고 이후 15분마다 계속한다. Retry-After가 더 길면 그 시간을 지킨다. 포기하지 않는다.
3. 확인이 성공했고 10분 넘게 보내지 못한 통지가 없을 때만 signal-url로 신호를 보낸다. 신호가 끊긴 것을 알아챌 외부 감시는 아직 없다.
4. 전용 스레드를 쓰므로 수신기가 느려도 자동 조회와 결과 전송을 막지 않는다.

적용 순서는 jjs_v1_alerter 생성, V13, 앱, payments.v1.alerts.enabled다. 켜는 즉시 **이미 풀리지 않은 거래와 전달되지 않은 결과도 알림 대상**이 된다. 문제가 생기면 이 설정만 끈다. 기존 경고 로그는 그대로 남고, 다시 켜면 이어서 비교한다. 결제 API와 이벤트 형식은 그대로여서 프로젝트를 바꿀 필요가 없다.

알림을 받은 사람은 원인을 확인한 뒤 로컬 전용 DB 소유자로 기록한다. $number는 메시지의 알림 번호, $reason은 INVESTIGATING, PG_INQUIRY, PLANNED, HANDLED 중 하나다. 이미 전달된 통지에 포함된 거래만 7일 동안 조용해진다. PG와 결과가 다른 거래는 HANDLED로 기록해야 끝나며, 다른 상황은 실제로 풀려야 끝난다.

```powershell
psql -X -h 127.0.0.1 -p 15432 -U jjs_v1_owner -d jjs_payment_v1 -v ON_ERROR_STOP=1 -v "number=$number" -v "reason=$reason" -f verification/acknowledge.sql
```

```sql
SELECT number, kind, project_id, level, opened_at, ended_at, notice, sent_at, attempts
FROM payment_v1.alerts WHERE ended_at IS NULL OR notice IS NOT NULL ORDER BY number;
```

## 취소 적용 순서와 수동 해소

1. 두 프로젝트의 수신자를 네 종류의 결과를 처리하는 버전으로 먼저 바꾼다. 이전 수신자는 유효한 순번 2를 모순으로 격리한다.
2. jjs_v1_canceler를 만든 뒤 V9를 적용한다. V9 이전 앱도 승인 결과는 그대로 저장하고 전송한다.
3. payments.v1.cancellation.enabled를 켜고 등록부에 payments:cancel을 추가한 다음 인증 서버에서 scope를 발급한다.

멈출 때는 payments:cancel 발급부터 거둔다. 취소 이벤트가 한 건이라도 생긴 뒤에는 수신자를 이전 버전으로 되돌리지 않는다. 승인 기능을 끄면 미확정 취소의 재조회도 멈추고, 자동 조회가 켜져 있으면 기동을 거부한다.

**처리권 저장 후 PG 호출 전에 종료된 취소**는 조회로 확정되지 않는다. PG에는 원승인만 있고, 이는 취소 요청이 늦게 처리되는 경우와 구별되지 않기 때문이다. [자동 재전송](#취소-자동-재전송)을 켜면 같은 작업 번호로 다시 보내 확정한다. 끈 상태에서는 결제가 UNKNOWN, 주문이 CANCEL_PENDING에 머물며 지급하지 않는다. **취소 내역이 없다는 이유만으로 CANCEL_REJECTED로 종결하지 않는다.** 늦은 취소가 성공하면 환불과 지급이 모두 일어날 수 있다. [담당자 종결](#담당자-종결)도 이 경우는 거부한다. PG에서 다른 작업으로 이미 전액 취소된 거래만 CANCELED로 끝낼 수 있다.

## 검증 및 복구

결제 저장소 루트에서 실행한다. 마지막 명령은 [로컬 인증 도구](../../jjs-auth-server/README.md)와 비어 있는 18080·15432·18086 포트가 필요하다. 전용 DB는 매번 임시 클러스터에서 생성하고 종료한다.

```powershell
.\gradlew.bat clean build
node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs
..\jjs-auth-server\.venv\Scripts\python.exe -B -u .\verification\keycloak_reads.py --database
```

[재기동 시험](../src/test/java/dev/jjs/payment/V1DatabaseTest.java)은 V5~V13 단일 적용과 Swagger 노출 경계를 확인한다. [생성 시험](../src/test/java/dev/jjs/payment/v1/V1CreationTest.java)은 실제 PostgreSQL에서 중복·경합·롤백·계정 권한을 확인한다. [승인 시험](../src/test/java/dev/jjs/payment/v1/V1ApprovalTest.java)은 호출 횟수를 세는 PG 대역으로 위 승인 기준을 검사한다. [취소 시험](../src/test/java/dev/jjs/payment/v1/V1CancellationTest.java)은 같은 방식으로 전액 취소 기준을 검사한다. [자동 조회 시험](../src/test/java/dev/jjs/payment/v1/LookupRecoveryTest.java)은 고객 요청 없이 위 자동 조회와 취소 재전송 기준을 검사한다. [종결 시험](../src/test/java/dev/jjs/payment/v1/V1ClosureTest.java)은 담당자 종결 기준을, [관리 경로 시험](../src/test/java/dev/jjs/payment/V1ClosureAccessTest.java)은 서명된 토큰의 접근 권한을 검사한다. [소유권 시험](../src/test/java/dev/jjs/payment/v1/V1AccessTest.java)은 실제 PostgreSQL과 주문 확인 HTTP 대역을 사용한다. [Keycloak 시험](../verification/keycloak_reads.py)은 실행 JAR과 임시 realm을 연결한다.

문제가 생기면 신규 요청을 중단하고 전용 DB 설정을 끈 뒤 정적 인증 설정도 비활성화하여 재기동한다. 생성만 멈추려면 payments.v1.creation.enabled를 끈다. 기존 조회는 유지된다. payments.v1.approval.enabled를 끄면 새 승인과 함께 **미확정 승인의 재조회도 멈춘다**. 끄기 전에 CONFIRMING과 UNKNOWN 거래를 먼저 확인한다. 처리권 커밋과 PG 요청 사이에 앱이 종료되면 승인은 PG가 만료를 알려 주거나 담당자가 종결할 때 끝난다. 취소는 조회로 확정되지 않으며 재전송을 켜야 끝난다. 자동으로 다시 승인하지 않는다. V5~V12 이력·소유권·거래와 전달 상태는 보존한다. 기존 /api로 자동 우회하거나 Flyway clean 또는 임의 소유권 변경으로 복구하지 않는다.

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

## 2026-12-28 결과 전달 시험

clean build에서 Java 104건 통과, 실패·건너뜀 0건. JavaScript 14건 통과. [전송 시험](../src/test/java/dev/jjs/payment/v1/ResultDeliveryTest.java)은 전용 권한, 비활성 상태, 처리권 경합·만료, 이전 처리권의 결과 거부, 10번째 전송 중단과 격리, HTTP 판정을 확인한다. 장시간 실시간 대기 대신 격리 DB의 만료 시각을 앞당겼다. 정적·DB 모드 Keycloak 회귀와 [HTTPS 통합 시험](../../jjs-platform-samples/acceptance.md)을 통과했다. 운영 환경 부하·독립 검토는 남아 있다.

## 2026-12-28 전액 취소 검증 기록

- 실제 PostgreSQL에서 [취소 시험](../src/test/java/dev/jjs/payment/v1/V1CancellationTest.java) 14건을 통과했다. 주문 확인과 PG 응답은 대역이며 취소와 조회 횟수를 따로 센다. 동시 취소 8건은 같은 의도와 서로 다른 의도 모두 PG 취소 1회였다.
- 응답 유실, 처리권 저장 직후 중단, 결과 저장 실패를 각각 만들었다. 모두 PG 취소를 다시 보내지 않았다. 유실과 저장 실패는 조회로 확정했고, 중단은 원승인만 조회되어 UNKNOWN을 유지했다.
- 승인 이벤트 본문의 필드 10개는 그대로이고 취소 결과에만 의도가 포함됐다. 승인자 계정으로 취소 명령을 만들 수 없었다.
- 별도 사본의 소스에 결함 8개를 하나씩 넣어 모두 검출했다. 재인증 생략, 미래 로그인 허용, 의도 미전달, 원승인을 거절로 해석, 잠금과 재확인 생략, PAID 검사 생략, 요청 내용 비교 생략, 처리 기한 무시다.
- clean build 8분 6초, Java 118건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. 임시 Keycloak 조회 회귀를 정적 설정과 DB 모드에서 통과했고, [HTTPS 통합 시험](../../jjs-platform-samples/acceptance.md)에서 재인증과 취소를 확인했다.
- 처리권 저장 직후 종료된 거래의 수동 해소 기능, 호출 빈도 제한 429, 비밀값 교체, 실제 PG 연결, 부하와 독립 검토는 남아 있다.

## 2026-12-29 자동 조회 검증 기록

- 실제 PostgreSQL에서 [자동 조회 시험](../src/test/java/dev/jjs/payment/v1/LookupRecoveryTest.java) 17건을 통과했다. PG 응답은 대역이고 승인·취소와 조회 횟수를 따로 센다. 구현 전에는 먼저 작성한 15건 중 11건이 실패했다. 나머지 4건은 권한과 설정, 또는 아무 일도 하지 않아야 하는 사례다.
- 별도 사본의 소스에 결함 12개를 하나씩 넣었다. 처음에는 10개만 검출했다. 후보 행의 잠금 생략과 만료된 처리권의 일정 변경을 놓쳤는데, 동시 실행 시험이 실행 순서에 따라 통과할 수 있었기 때문이다. 순서를 고정한 시험 2건을 추가해 모두 검출했다.
- clean build 9분 25초, Java 135건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. 임시 Keycloak 조회 회귀를 정적 설정과 DB 모드에서 통과했다.
- 이 회귀를 Git Bash에서 실행했을 때는 검사 항목을 통과한 뒤 Keycloak이 Ctrl+C에 반응하지 않아 종료 시간 초과로 실패했다. 같은 JAR을 PowerShell에서 실행하면 통과했다. 위 명령은 PowerShell에서 실행한다.
- [HTTPS 통합 시험](../../jjs-platform-samples/acceptance.md)에서 고객 세션을 없앤 뒤 유실된 승인과 취소를 자동 조회로 확정했다.
- PG의 인증 만료는 시험용 대역으로만 확인했다. 외부 알림 연결, 사람이 처리하는 해소 건, 확정된 거래에 늦게 온 모순된 결과의 경보, 오래된 조회 기록 정리, 실제 PG 연결, 부하와 독립 검토는 남아 있다.

## 2026-12-30 취소 자동 재전송 검증 기록

- 실제 PostgreSQL에서 [복구 시험](../src/test/java/dev/jjs/payment/v1/LookupRecoveryTest.java) 38건을 통과했다. 그중 21건이 재전송 시험이고, 기존 17건은 재전송을 끈 상태로 기대값을 바꾸지 않았다. PG 응답은 대역이며 취소 요청 수와 실제 취소 수를 따로 센다. 구현 전에는 먼저 작성한 20건 중 14건이 실패했다. 나머지 6건은 보내지 않아야 하는 사례다.
- 기존 시험의 "PG 호출 중 열린 트랜잭션 없음" 검사는 동시에 실행되는 다른 작업자의 순간적인 질의를 잘못 잡을 수 있어, 트랜잭션을 열어 둔 채 대기하는 연결만 보도록 바꿨다.
- 별도 사본의 소스에 결함 17개를 하나씩 넣었다. 처음에는 16개를 검출했다. 놓친 하나는 사유를 읽은 뒤 확정된 취소를 다시 보내는 경우였고, 순서를 고정한 시험을 추가해 검출했다. 이 과정에서 무작위 암호문에 따라 가끔 실패하는 새 시험 코드 하나도 고쳤다.
- clean build 9분 36초, Java 156건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. 복구 시험은 세 번 더 반복해 모두 통과했다. 임시 Keycloak 조회 회귀를 정적 설정과 DB 모드에서 통과했다.
- [HTTPS 통합 시험](../../jjs-platform-samples/acceptance.md)에서 모의 PG에 도착하지 않은 취소를 고객 없이 다시 보내 취소 1건, 지급 0회로 끝냈다.
- 실제 PG가 같은 멱등 키에 저장된 일시 오류를 돌려주는지, 어떤 오류를 확정 거절로 볼지는 확인하지 않았다. 담당자 종결, 외부 알림 연결, 확정된 거래에 늦게 온 모순된 결과의 경보, 부하와 독립 검토는 남아 있다.

## 2026-12-30 담당자 종결 검증 기록

- 실제 PostgreSQL에서 [종결 시험](../src/test/java/dev/jjs/payment/v1/V1ClosureTest.java) 29건과 서명된 토큰을 쓰는 [관리 경로 시험](../src/test/java/dev/jjs/payment/V1ClosureAccessTest.java) 1건을 통과했다. PG 응답은 대역이며 조회와 쓰기를 따로 센다. 스키마와 빈 구현만 있을 때는 종결 시험 29건 중 28건이 실패했다. 나머지 1건은 스키마만으로 충족되는 DB 권한 시험이다.
- 구현 중 결함 두 개를 시험으로 찾아 고쳤다. 종결 기록을 요구하는 트리거가 승인자와 취소자에게도 종결 테이블의 읽기 권한을 요구해 일반 승인과 취소를 막을 뻔했다. 로그인이 오래된 담당자에게는 재인증 요구보다 거래의 존재 여부가 먼저 드러났다.
- 별도 사본의 소스에 결함 35개를 하나씩 넣었다. 처음에는 30개를 검출했다. 놓친 것은 앱의 용도 검사 생략, 발견한 결과의 즉시 조회 생략, 늦은 모순의 기록 생략, 트리거 생략, 확인 시각 위조 권한이다. 다른 방어 장치가 대신 막거나 시험이 거부 이유를 구별하지 않았기 때문이다. 운영 코드는 그대로 두고 시험을 강화해 모두 검출했다.
- clean build 14분 28초, Java 186건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. 이후에는 종결 시험만 강화했고 그 시험을 다시 통과했다. 종결과 복구 시험 68건은 세 번 반복해 모두 통과했다. 임시 Keycloak 조회 회귀를 정적 설정과 DB 모드에서 통과했다.
- [HTTPS 통합 시험](../../jjs-platform-samples/acceptance.md)에서 PG 화면에서 취소된 거래와 PG에 도착하지 않은 승인을 종결해 프로젝트 주문까지 전달했다. PG 쓰기와 지급은 늘지 않았다.
- 2027-01-01에 HTTPS 통합 시험의 고정 등급을 실제 비밀번호와 OTP 로그인으로 바꿔 다시 통과했다. 결제 서버 코드는 바꾸지 않았다.
- 같은 날 등급이 없거나 목록·객체·참거짓 값인 토큰과 온라인 확인에 응답이 없는 경우를 관리 경로 시험에 추가했다. 각각 403과 503이다. 사본에 결함 3개를 넣어 모두 검출했다.
- HTTPS 통합 시험에서 Keycloak을 멈췄다. 종결은 503이었고, 자동 조회는 승인을 확정했으며, 결과는 Keycloak이 돌아온 뒤 전달됐다. **중단이 약 11시간을 넘으면 전송 10회를 모두 써서 격리되므로 수동 재전송이 필요하다.** 서버 로그에서 비밀값과 결제 키는 나오지 않았다.
- 토스의 주문번호 조회와 거래 목록, 실제 PG, 외부 알림 연결, 부하와 독립 검토는 남아 있다.

## 2027-01-01 결제 알림 검증 기록

- 실제 PostgreSQL과 127.0.0.1의 가짜 수신기로 [알림 시험](../src/test/java/dev/jjs/payment/v1/PaymentAlertsTest.java) 33건을 통과했다. 확인할 때마다 앞뒤의 결제·명령·이력·이벤트·전송·조회 기록을 비교해 달라지지 않는 것을 검증했다.
- 별도 사본의 소스에 결함 22개를 하나씩 넣었다. 처음 20개 중 16개를 검출했다. 놓친 것은 서버 간 잠금 생략, 보내기 전에 전달된 것으로 기록하는 경우, 상황이 나빠진 뒤에도 남는 확인 기록, 알리지 않은 거래까지 확인 처리하는 경우다. 운영 코드는 그대로 두고 시험을 강화했고, 종료된 처리권을 다시 얻지 못하는 경우와 도착 전 확인을 추가해 모두 검출했다.
- 첫 전체 빌드에서는 관리 경로 시험 1건이 실패했다. 시험이 새 DB 계정을 만들지 않아 V13 적용이 거부됐기 때문이다. **기존 DB에서도 jjs_v1_alerter를 먼저 만들지 않으면 앱이 시작하지 않는다.**
- clean build 14분 30초, Java 219건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. 임시 Keycloak 조회 회귀를 정적 설정과 DB 모드에서 통과했다.
- 확인 기록 SQL은 임시 PostgreSQL에서 psql로 실행했다. 허용하지 않는 사유는 거부됐고 없는 번호는 0건이었다.
- [HTTPS 통합 시험](../../jjs-platform-samples/acceptance.md)에서 미확정 취소, 담당자 종결, Keycloak 중단으로 늦어진 결과를 알리고 해소했다. 메시지와 로그에서 비밀값과 결제 키는 나오지 않았다.
- 실제 메신저와 메일, 신호가 끊긴 것을 알아챌 외부 감시, 계획된 중단, 거래가 많이 쌓였을 때의 조회 시간, 독립 검토는 남아 있다.

## 2027-01-02 토스 연결 검증 기록

자동 시험은 로컬 가짜 토스 서버만 사용했다. 실제 토스 테스트는 마지막에 한 번 진행했다.

- 실제 PostgreSQL과 실제 토스 호출 코드, 127.0.0.1의 가짜 토스로 [연결 시험](../src/test/java/dev/jjs/payment/v1/TossV1Test.java) 19건을 통과했다. 승인·취소 응답 유실, 동시 승인 6건, 금액·주문번호·통화 불일치, 카드 거절, 처리권 저장 뒤 종료, 조회 실패와 미발견, 잘못된 키, 상점 불일치를 포함한다. 어느 경우에도 승인 요청은 한 번이었다.
- 추가한 보호 장치에 결함 7개를 하나씩 넣었다. 결제 서버의 상점 일치 검사, 조회 일정의 상점 확인, 제외 기능의 시작 거부, 응답 금액 비교와 샘플의 paymentType, 복귀 금액, 실패 코드 검사다. 처음에는 응답 금액 비교를 없애도 시험이 통과했다. 가짜 응답의 잔액이 달라 다른 검사에서 먼저 걸렸기 때문이다. 시험을 고친 뒤 7개를 모두 검출했고 코드는 원래대로 되돌렸다.
- clean build 15분 12초, Java 238건·JavaScript 14건 통과. 실패·오류·건너뜀 0건이다. 모의 PG의 [HTTPS 통합 시험](../../jjs-platform-samples/acceptance.md)도 기존 횟수 그대로 통과했다.
- 같은 날 실제 토스 테스트에서 10,000원 승인 1건과 전액 취소 1건이 확정됐다. 카드 인증은 사용자가 했다. 결과 이벤트는 승인과 취소 1건씩이고, 결제 서버 로그에서 오류와 비밀값은 나오지 않았다. 토스에 따로 조회해 대조하지 않았고 요청 수는 작업 건수로 추론했다.
- 토스의 실제 오류 응답, 미발견 거래를 끝내는 방법, 부하와 독립 검토는 남아 있다.
