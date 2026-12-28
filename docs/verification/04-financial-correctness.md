# 금융 거래 정합성 통합 검증

실제 결제 HTTP 서버, MySQL 8.0.45, Redis 7.2.13에서 결제 고객의 이중 차감과 가맹점 미지급·중복 지급을 검증한다. 허용된 결과는 승인·이체·정산이 각각 한 건으로 수렴하거나 확정 거절의 경우 계좌와 원장에 금전 효과가 남지 않는 것이다.

## 비교 기준

원격 master `b3ea7c8b0563401ae0a33d24c12480ef6642185b`의 애플리케이션 JAR를 실행하고 HTTP POST 1건을 보냈다. 구매자 10,000원 차감, 가상계좌 10,000원 적재, 가맹점 잔액 변화 0원, 거래 `PENDING_SETTLEMENT` 1건, 정산 `PENDING` 1건, 멱등 키 `COMPLETED` 1개를 확인했다. 응답은 HTTP 200이었고 정산 예정 금액은 원금 10,000원, 수수료 350원, VAT 35원, 실지급액 9,615원이었다. 이전 미커밋 계측 환경에서 보고한 HTTP 500은 이 커밋의 정상 요청에서 관찰되지 않았다. 신규 종단간 대사 검사를 같은 기준에 실행하면 은행 참조 컬럼이 없어 첫 거래의 승인-내부 원장 대조에서 실패한다.

대사 커밋 e5f51a6을 적용한 중간 후보는 동일 테스트에서 정상 결제, 226건 혼합 요청의 응답 분류, 확정 거절의 무효과, 타임아웃 승인 원장과 미차감 상태까지 통과했다. 복구 설계 적용 전에는 타임아웃 키가 PROCESSING에 남아 해당 수용 검사에서 실패했다. 복구 후보 44890cc에서는 해당 키가 COMPLETED로 전환됐고, 결제 승인·거래·정산 146건과 정산 전 잔액까지 확인했다. 가맹점 지급 승인에 안정된 키를 쓰기 전이라 첫 지급의 은행 원장 대조에서 실패했다.

## 검증 시나리오

- 정상 결제 1건과 동일 키 재호출에서 같은 거래 ID, 구매자 차감, 가상계좌 적재, 정산 행, 키 상태 및 은행 참조를 먼저 확인한다.
- 스레드 최대 24개에서 고유 키 128개, 동일 키 16개당 6회, 확정 거절 1회, 승인 커밋 후 응답 타임아웃 1회를 섞어 226건을 보낸다. 동시 발생을 위한 요청 셔플은 고정 시드를 사용한다.
- 테스트 AOP는 지정한 구매자의 은행 승인 호출에서만 확정 거절을 반환하거나, 실제 모의 은행 승인 저장 이후 타임아웃을 반환한다. 타임아웃 직후 구매자 잔액과 내부 거래 건수는 그대로이며 승인 원장 1건을 확인한다. 스케줄 타이머는 격리하고 테스트에서만 오래된 거래 판정 시간을 0초로 두며 실제 자동 복구 진입점을 직접 실행한다.
- 실제 일일 정산 진입점을 두 번 실행한다. 합성 당일 정산 정책 거래만 지급하고 D+2 정책 거래는 전액 보관한다. 고정 원금·수수료·VAT의 반올림 경계값으로 거래별 실지급·정산일·정책 스냅샷을 검사한다. 각 구매자, 가상계좌, 두 가맹점의 기대 잔액 및 거래별·계좌별 승인과 지급 건수를 대조한다.
- 226건 혼합 요청과 별도 일련 요청 3건이 검증 조건이다. 목표는 완료 결제 146건, 당일 지급 74건, 미래 정산 72건, 확정 거절 1건, 승인 타임아웃 복구 1건, 미확정 및 미발사 0건이다. 응답 지연이나 처리량 성과는 측정 범위에서 제외한다.


## 관찰 결과

01~03 통합 후보 54f9782와 검증 커밋 1287c2e에서 실제 HTTP, MySQL, Redis로 수용 조건을 통과했다.

| 관찰 대상 | 결과 |
| --- | --- |
| 혼합 HTTP | 226건 계획·226건 응답, 별도 POST 3건, 미발사·전송 실패 0건 |
| 완료 결제와 원장 | 키 146개, 승인 146건, 내부 거래 146건, 정산 레코드 146건 |
| 예외 및 복구 | 진행 중 중복 응답 18건, 확정 거절 1건의 금전 효과 0건, 승인 타임아웃 1건 복구, 미확정 0건 |
| 가맹점 지급 | 당일 지급과 독립 승인 각각 74건, 가맹점 순입금 733,365원, 미래 정산 72건 지급 0건 |
| 금융 금액 | 원금 합계 836,160원, 수수료 28,563원, VAT 2,664원, 가상계좌 순증 102,795원 |
| 재실행 | 같은 일일 정산 진입점을 다시 실행한 후 추가 지급·승인 0건 |

중복 진행 중 응답 수는 스레드 순서에 따라 달라진다. 수용 기준은 거래별 영수증과 승인·이체·지급이 각각 한 건으로 수렴하는지다.
## 재현

아래 고정 포트는 루프백에만 연결한다. 이 검사는 전용 `pg_correctness` DB 스키마를 생성하고 종료 시 삭제하므로 별도 테스트 컨테이너에서 실행한다. 앱의 일반 테스트 실행에서는 명시적 환경 변수 없이 이 시나리오가 비활성화된다.

```powershell
docker run -d --name pg-fintech04-mysql -p 127.0.0.1:13384:3306 -e MYSQL_ROOT_PASSWORD=isolated-root -e MYSQL_DATABASE=pg_correctness -e MYSQL_USER=pg_correctness -e MYSQL_PASSWORD=isolated-user mysql:8.0.45
docker run -d --name pg-fintech04-redis -p 127.0.0.1:16384:6379 redis:7.2.13
docker exec -e MYSQL_PWD=isolated-user pg-fintech04-mysql mysql -u pg_correctness pg_correctness -e "SELECT 1"
docker exec pg-fintech04-redis redis-cli PING
$env:PG_FINANCE_CORRECTNESS='true'
$env:PG_FINANCE_MYSQL_PORT='13384'
$env:PG_FINANCE_REDIS_PORT='16384'
$env:PG_FINANCE_MYSQL_PASSWORD='isolated-user'
.\gradlew.bat test --tests '*FinancialCorrectnessIntegrationTest' --rerun-tasks
```

MySQL 초기화 후 `SELECT 1`이 성공하면 테스트를 실행한다. 결과 XML은 `build/test-results/test/TEST-com.toss.cashback.correctness.FinancialCorrectnessIntegrationTest.xml`에 있으며, 성공 시 `FINANCE_CORRECTNESS` 줄에 요청 수, 거래 수, 승인·지급 건수, 잔액 차액을 남긴다. 실행을 마친 뒤 이 검증용 컨테이너를 중지한다.

```powershell
docker stop pg-fintech04-mysql pg-fintech04-redis
```

은행 원장은 승인 커밋과 HTTP 응답 손실을 분리할 수 있는 프로젝트의 모의 어댑터다. Redis, MySQL, 결제 HTTP와 복구·정산 서비스는 실제 애플리케이션 코드로 실행했다. 외부 은행 망과 운영 계좌 잔액은 검증 범위에 포함되지 않는다.
