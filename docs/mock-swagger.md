# 로컬 mock API를 Swagger UI로 확인하기

[개발 로드맵의 작업 경계](../../jjs-platform-docs/development/roadmap.md#두-세션의-작업-경계)에 따라 springdoc이 [현재 API](../README.md#현재-api) 6개를 실행 중인 앱에서 읽는다. 이 문서의 대상은 로컬 모의 결제다. 공통 계약 파일을 생성하거나 갱신하지 않는다.

## 임시 DB로 실행

새 PowerShell 창에서 결제 저장소 루트로 이동한다. 기존 서버가 8080을 쓰고 있다면 먼저 종료한다.

```powershell
$env:PAYMENTS_DOCS_ENABLED = 'true'
try {
    .\gradlew.bat demo --args=normal --console=plain
} finally {
    Remove-Item Env:PAYMENTS_DOCS_ENABLED -ErrorAction SilentlyContinue
}
```

`Press Enter`가 보이면 다음 주소를 연다. 데모 종료 시 터미널에서 Enter를 누른다. 주문은 임시 PostgreSQL과 함께 사라진다. Windows에서 데모와 Gradle 테스트가 같은 임시 PostgreSQL 실행 파일을 공유할 수 있으므로 데모를 종료한 뒤 전체 테스트를 시작한다.

| 주소 | 용도 |
|---|---|
| [Swagger UI](http://127.0.0.1:8080/swagger-ui/index.html) | 각 작업을 펼쳐 Try it out → Execute |
| [OpenAPI JSON](http://127.0.0.1:8080/v3/api-docs) · [YAML](http://127.0.0.1:8080/v3/api-docs.yaml) | 앱이 생성한 현재 명세 |
| [결제 화면](http://127.0.0.1:8080/) | 기존 모의 카드 인증 및 결제 흐름 |

기존 로컬 PostgreSQL을 쓰려면 [mock DB 접속 환경변수](../README.md#기존-db로-앱-실행)를 설정한 후 다음 명령으로 실행한다. 모의 거래가 해당 DB에 저장된다.

```powershell
.\gradlew.bat bootRun --args="--spring.profiles.active=mock --payments.docs.enabled=true"
```

## 한 주문으로 확인하는 순서

1. `GET /api/checkout`에서 `mode=mock`, `clientKey=null`, `reasonLimit=200`을 확인한다.
2. `POST /api/payments`를 본문 없이 실행한다. 201 응답의 내부 UUID인 `id`와 주문번호인 `orderId`를 구분한다.
3. `POST /api/payments/confirm`의 본문에 방금 받은 `orderId`, 숫자 `amount` 10000, 가상의 `paymentKey`를 입력한다. 테스트용 식별자는 PowerShell의 `[guid]::NewGuid().ToString()`으로 주문마다 새로 만든다. 실제 결제 정보는 사용하지 않는다.
4. `GET /api/payments/{id}`의 경로에는 2단계의 `id`를 넣는다. 정상 모드에서는 `PAID`와 이력 3건을 확인한다.
5. `POST /api/payments/{id}/cancel`에 가상의 `cancelReason` 한 필드만 보내고 상세 조회에서 `CANCELED`와 이력 5건을 확인한다.
6. 응답 유실을 확인하려면 임시 DB 실행 명령에서 `--args=normal`을 빼고 새 주문으로 진행한다. 승인 결과가 202면 `POST /api/payments/{id}/reconcile`로 확인한다. 이 데모의 취소는 첫 재조회가 보류되고 두 번째 재조회에서 확정된다. 불확실한 승인·취소는 재전송하지 않는다.

Swagger UI의 Execute는 실제 로컬 API를 호출한다. 토스 인증을 진행하거나 외부 결제 키를 입력하는 화면이 아니다. Swagger UI는 BaseLayout으로 명세 입력란을 숨기고, 외부 검증기와 URL 쿼리 설정 덮어쓰기, 인증 정보 영속화를 끈다. API 서버는 같은 출처의 상대 경로 `/`다.

## 노출 조건

기본적으로 Swagger UI와 JSON·YAML 명세는 비활성화되어 있다. `payments.docs.enabled=true`, 유효 프로필이 `mock` 하나(기본 프로필 포함), 바인딩 주소가 `127.0.0.1`인 경우만 연다. springdoc 자체 스위치만으로는 켤 수 없다. `toss-test`, 추가 프로필이 있는 경우, 그 외 주소에서는 열지 않는다. 기존 앱은 운영 전용 프로필을 지원하지 않는다. 이 설정은 운영 인증을 제공하지 않으므로 프록시나 터널로 공유하지 않는다.

## 검증 기록

2026-12-25 Windows · Java 17 · Spring Boot 4.2.1 · springdoc 3.3.1 · Swagger UI 5.36.0

| 조건 | 검증 범위 |
|---|---|
| 기본 실행, mock에서 springdoc 스위치만 강제 | 패키징한 JAR의 UI, 설정, JSON, YAML, 초기화 JS, 번들 및 WebJar 직접 경로 404 |
| toss-test, mock과 prod 동시 활성화 | 가상 키와 격리 DB로 실행. 문서 옵션과 springdoc 스위치를 모두 강제로 켜도 위 경로 404 |
| 운영 프로필 단독, mock과 toss-test 혼합, 전체 인터페이스 바인딩 | [초기화 조건 테스트](../src/test/java/dev/jjs/payment/MockDocsTest.java)로 두 스위치 비활성 확인. 실제 운영 서버 기동이나 외부 바인딩은 수행하지 않음 |
| 문서를 켠 mock | UI, 초기화 JS, JSON, YAML 및 기존 결제 화면 확인. checkout 1개, payments 5개. 나머지 경로는 명세에서 제외 |
| 명세와 동작 | 임시 DB에서 요청·응답 구조, 201 생성, 승인 응답 유실 202, 재조회와 전액 취소 200, 400·404·409 오류 확인. 저장소 오류 503은 기존 장애 주입 회귀로 확인 |

헤드리스 Chrome에서 작업 6개를 확인했다. 외부 명세 입력란과 외부 validator 표시가 없었다. 로컬에서 `openapi-spec-validator`로 3.1 명세를 검사하고 JSON·YAML을 파싱해 동등성을 확인했다. 정상 모드에서 별도의 HTTP 클라이언트로 6개 작업을 호출해 승인·취소 요청 및 200·201·409 응답을 생성 스키마와 대조했다. 토스 거래, 실결제, 공통 인증 변경은 수행하지 않았다.

변경 전 Java 53건과 JavaScript 8건이 통과했다. 변경 후 `.\gradlew.bat clean build`에서 Java 56건(기존 53건과 문서화 3건), `node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs`에서 8건이 통과했다. 총 64건이며 실패·오류·건너뜀은 모두 0건이다.

첫 변경 후 전체 빌드에서는 데모를 함께 실행했고 데모 종료 직후 임시 PostgreSQL 폴더에 `pg_ctl.exe`와 `postgres.exe`가 없어 테스트 8건이 실패했다. 데모 종료 상태에서 동일한 전체 빌드를 단독 실행하면 실행 파일이 복원되고 전부 통과했다. 테스트 조건과 기존 회귀 검사는 유지했다.

참고 자료는 [springdoc 호환성 표](https://springdoc.org/faq.html)와 [Swagger UI 설정](https://swagger.io/docs/open-source-tools/swagger-ui/usage/configuration/)이다.
