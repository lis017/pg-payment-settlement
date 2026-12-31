# 관리자 복구 승인과 감사

관리자 복구 요청은 일반 결제 API와 다른 보안 체인을 사용합니다. 요청자와 승인자의 구분은 서버에서 확인한 주체 이름을 비교합니다. 감사 데이터에는 승인 요청 ID, 작업자, 정형화한 사유, 결제 상태 전후, 결과와 안정적인 오류 코드를 기록합니다.

## 운영자 설정

관리 경로는 기본적으로 HTTPS를 요구합니다. HTTP 예외 설정은 격리한 검증 환경에서만 사용합니다. 서로 다른 실제 운영자에게 별도 계정을 발급하고 해시는 비밀 저장소를 통해 외부 설정으로 주입합니다. 세 권한은 조회 `RECOVERY_READ`, 요청 `RECOVERY_REQUEST`, 승인 `RECOVERY_APPROVE`입니다. 요청과 승인 권한을 함께 가진 사람도 본인이 만든 요청을 승인할 수 없습니다.

```yaml
cashback:
  admin:
    operators:
      - username: incident-requester
        password-hash: '${PG_REQUESTER_BCRYPT}'
        authorities: [RECOVERY_REQUEST]
      - username: incident-approver
        password-hash: '${PG_APPROVER_BCRYPT}'
        authorities: [RECOVERY_APPROVE]
      - username: incident-reader
        password-hash: '${PG_READER_BCRYPT}'
        authorities: [RECOVERY_READ]
```

승인 예정인 거래가 먼저 자동 복구되면 승인 결과는 `NO_CHANGE`로 남습니다. 최초 승인자만 같은 승인 ID를 다시 호출해 미완료 실행을 재시도할 수 있습니다. 감사 조회는 100건 단위이고, 더 필요하면 마지막 이벤트 ID를 `afterId`로 보냅니다. 기존 자동·수동 복구 시도는 기존 복구 이력 API로 조회합니다. 승인 자체를 먼저 커밋하고 결제 상태 변경, 최종 승인 상태와 성공 감사 이력을 하나의 트랜잭션으로 커밋합니다. 실행이 롤백되면 실패 이력을 별도 트랜잭션으로 남깁니다.

## 재현

Windows에서 `.\gradlew.bat test --tests '*AdminRecoverySecurityIntegrationTest'`로 H2와 MockMvc, 로컬 HTTP를 확인합니다. MySQL의 행 잠금 경로는 폐기 가능한 로컬 MySQL 8.0의 `pg_admin_test` 스키마에서 동일 테스트를 실행합니다. `PG_ADMIN_TEST_MYSQL_URL`을 `jdbc:mysql://127.0.0.1:<포트>/pg_admin_test`로 지정하고 테스트용 `PG_ADMIN_TEST_MYSQL_PASSWORD`를 프로세스에만 주입합니다. 테스트는 이 스키마의 테이블을 재생성합니다. 실제 운영 데이터는 사용하지 않습니다.

기준 커밋 `b3ea7c8`에 같은 MockMvc 진입점으로 요청했을 때 인증 없는 복구 이력 조회가 HTTP 200으로 응답했습니다. MySQL 8.0.45와 Redis 7.2.13에서 관리자 검증 7개와 자동·수동 경합 및 롤백 시나리오 2개를 통과했습니다. 같은 승인 요청을 동시에 실행해 정산 레코드 1건과 수동 복구 이력 1건을 확인했습니다. 정산 삽입 직후 예외를 주입하면 정산은 롤백되고 최초 승인과 실패 감사는 남았습니다. 같은 승인자가 재시도하면 정산이 1건 생성됐습니다.

자동 복구가 행을 잠근 동안 관리자가 승인하는 조건에서 웹 요청의 영속성 컨텍스트가 직전 승인 단계에서 읽은 상태를 재사용해 정산은 1건이었으나 자동·수동 시도가 각각 `SUCCESS`로 집계되고 수동 감사가 `APPLIED`로 기록되는 것을 재현했습니다. 각 트랜잭션의 첫 잠금 조회 전에 그 컨텍스트를 비운 뒤 같은 조건에서 자동 실행 성공 1건, 수동 `NO_CHANGE` 1건, 정산 레코드 1건을 확인했습니다. 경합 재현에는 `RecoveryConcurrencyIntegrationTest`를 사용합니다.

MySQL 8.0.45의 별도 스키마에서 [MySQL 변경 스크립트](../../ops/sql/05-admin-controls.sql)를 적용해 두 테이블, 외래 키와 요청자·승인자 분리 제약을 확인했습니다. 배포를 되돌릴 때는 관리자 변경 경로를 차단하고 두 테이블의 이력을 보존합니다. 기존 바이너리로 복귀하는 경우 이전의 공개 관리 경로는 배포 경계에서 계속 차단해야 합니다.

## 거래 ID로 감사 이력 조회

GET /api/v1/admin/payments/{transactionId}/audit는 RECOVERY_READ 권한으로 거래 이벤트와 기존 관리자 복구 감사 이력을 반환한다. 각 배열은 ID 오름차순으로 최대 100건이다. 다음 페이지는 afterTransactionId와 afterAdminId에 각 배열의 마지막 ID를 전달한다. 거래 이벤트는 현재 일반 결제의 인증 주체를 추정하지 않고 SYSTEM으로 기록한다. 관리자 이벤트는 기존 인증 주체와 정형 사유를 사용한다.

새 내부 이체, 요청 확정 경로의 정산 대기 전이, 가맹점 지급, 부분환불을 해당 업무 상태와 같은 트랜잭션에 기록한다. 관리자 복구 기록은 기존 테이블을 조회한다. 감사 쓰기에 실패하면 해당 내부 DB 단계도 롤백되어 기존 복구 경로로 다시 시도한다. 과거 거래에는 신규 거래 이벤트를 소급 생성하지 않는다. 원본 요청, 계좌번호, 멱등 키와 인증 정보는 신규 감사 행에 보관하지 않는다.

배포 전 ops/sql/08-payment-audit.sql을 적용한다. 앱 롤백 시 기저 테이블과 감사 이력은 보존한다. 재현은 PaymentAuditIntegrationTest의 정상·중복·권한·장애 주입과 기존 AdminRecoverySecurityIntegrationTest를 실행한다.
