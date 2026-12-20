package com.llmtollgate.gateway.credit;

import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 같은 정산 테스트를 실제 MySQL 8.4(운영과 같은 버전)에서 한 번 더 돌린다.
 * 날짜 계산(CAST, TIMESTAMPADD, CURRENT_DATE)과 집계 SQL이 H2와 MySQL에서 똑같이 동작하는지 확인하려고.
 */
@Testcontainers(disabledWithoutDocker = true)
class DailySettlementJobMySqlTest extends DailySettlementJobTest {

    @Container
    @ServiceConnection
    static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4");
}
