# 결제 API 작업

- 플랫폼 전체 작업에서는 [공통 지침](../jjs-platform-docs/workspace/AGENTS.md)을 함께 적용한다. 단독 체크아웃에서는 [README](README.md)와 [결제 기획서](docs/jjs-payment-api-plan.md), [검증 기록](docs/handoff.md)을 먼저 확인한다.
- 현재 실행 범위는 로컬 mock과 toss-test다. 운영 연동은 미구현이다. 외부 테스트 거래나 실결제, 공개 배포를 로컬 검증에 포함하지 않는다.
- 기존 Flyway V1~V4를 보존한다. PG 응답 대기 중 가맹점 DB 잠금을 유지하지 않는다. 결과가 미확정이면 기존 거래를 조회하며 승인을 자동 재전송하지 않는다. 취소는 v1 복구 작업만 [정한 조건](docs/v1-database.md#취소-자동-재전송)에서 같은 작업 ID로 최대 3회 다시 보낼 수 있다. 기존 /api 취소는 재전송하지 않는다.
- 인증·소유권·금액·경합·복구를 변경할 때는 먼저 거부 및 실패 조건을 고정한다. PG 요청 횟수와 원장, 이력 및 상태를 대조한다. 고위험 변경은 기대 결과를 따로 검토한다.
- 저장소 루트에서 Java 회귀는 `.\gradlew.bat clean build`, JS 회귀는 `node --test src/test/js/toss.test.mjs src/test/js/recovery.test.mjs`로 확인한다. 문서만 변경하면 링크와 형식을 확인한다.
- 결제 키, 인증 헤더, 토큰, 콜백 원문과 취소 사유는 로그나 결과물에 남기지 않는다.
