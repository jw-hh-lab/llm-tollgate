package com.llmtollgate.gateway.credit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import com.llmtollgate.gateway.admin.CustomerService;
import com.llmtollgate.gateway.chat.LlmCallLogRepository;
import com.llmtollgate.gateway.chat.LlmCallLogRepository.CallLog;

/**
 * 하루치 원장과 호출 기록을 대조하는 일별 정산.
 * 다른 테스트와 DB를 나누려고 설정 한 줄을 다르게 줘서 별도 컨텍스트(별도 메모리 DB)로 돈다.
 */
@SpringBootTest(properties = "tollgate.reconcile.stale-reservation-after=301s")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class DailySettlementJobTest {

    @Autowired
    DailySettlementJob job;
    @Autowired
    CreditService credits;
    @Autowired
    CustomerService customers;
    @Autowired
    LlmCallLogRepository callLogs;
    @Autowired
    JdbcClient jdbc;
    @Autowired
    MockMvc mvc;

    private void log(String requestId, long customerId, String status, long charged) {
        callLogs.insert(new CallLog(requestId, customerId, "gemini-3.1-flash-lite", status, null, 10L, 10L, false,
                100, charged, 100L, 200L, null));
    }

    /** 모든 기록을 어제 정오(DB 시계 기준)로 옮긴다 */
    private void moveEverythingToYesterday() {
        String noonYesterday = "TIMESTAMPADD(HOUR, 12, TIMESTAMPADD(DAY, -1, CURRENT_DATE))";
        jdbc.sql("UPDATE credit_ledger SET created_at = " + noonYesterday).update();
        jdbc.sql("UPDATE llm_call_log SET created_at = " + noonYesterday).update();
    }

    @Test
    void 어제까지의_원장과_호출_기록을_대조해_고객별로_합계를_남기고_불일치를_센다() throws Exception {
        long customer = customers.create("settle", 1_000).customerId();

        credits.reserve(customer, "r1", 100);              // 정상: 원장 30, 기록 30
        credits.settle(customer, "r1", 100, 30);
        log("r1", customer, "SUCCESS", 30);

        credits.reserve(customer, "r2", 100);              // 불일치: 원장 40, 기록 35
        credits.settle(customer, "r2", 100, 40);
        log("r2", customer, "SUCCESS", 35);

        credits.reserve(customer, "r3", 50);               // 실패 환불: 원장 0, 기록 0
        credits.refund(customer, "r3", 50);
        log("r3", customer, "FAILED", 0);

        credits.reserve(customer, "r4", 20);               // 서버가 죽어 예약만 남음 → 정산 전에 환불되어야 한다

        log("cache-1", customer, "CACHE_HIT", 0);          // 캐시 적중 (원장 없음)
        moveEverythingToYesterday();

        List<DailySettlementJob.DaySummary> days = job.settlePendingDays();

        LocalDate yesterday = jdbc.sql("SELECT TIMESTAMPADD(DAY, -1, CURRENT_DATE)").query(LocalDate.class).single();
        assertThat(days).containsExactly(new DailySettlementJob.DaySummary(yesterday, 1, 4, 1, 0));

        Map<String, Object> row = job.customersOf(yesterday).get(0);
        assertThat(((Number) row.get("credits_charged")).longValue()).isEqualTo(70);   // 30 + 40 + 0 + 0
        assertThat(((Number) row.get("log_charged")).longValue()).isEqualTo(65);       // 30 + 35 + 0
        assertThat(((Number) row.get("credits_topped_up")).longValue()).isEqualTo(1_000);
        assertThat(((Number) row.get("cache_hits")).intValue()).isEqualTo(1);
        assertThat(((Number) row.get("mismatches")).intValue()).isEqualTo(1);
        assertThat(((Number) row.get("pending")).intValue()).isZero();

        // 죽은 요청(r4)은 정산 전에 전액 환불되어 잔액이 맞는다: 1000 - 30 - 40
        assertThat(credits.balance(customer)).isEqualTo(930);

        // 같은 날은 다시 처리하지 않는다
        assertThat(job.settlePendingDays()).isEmpty();

        mvc.perform(get("/admin/settlements/" + yesterday).header("X-Admin-Token", "test-admin"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].mismatches").value(1));
        mvc.perform(get("/admin/settlements/" + yesterday)).andExpect(status().isForbidden());
    }
}
