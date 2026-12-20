package com.llmtollgate.gateway.credit;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * 일별 정산 (일정표 9~10주차): 하루치 원장과 호출 기록을 대조해 고객별 합계를 남기고, 서로 안 맞는 요청을 찾는다.
 *
 * <p>서버는 쓸 때만 켜서 정해진 시각에 돌 수 없다(11/9 결정). 그래서 켜지고 1분 뒤와 그 뒤 1시간마다,
 * 아직 정산하지 않은 날짜를 오래된 날부터 순서대로 처리한다. 오늘은 아직 끝나지 않은 날이라 어제까지만 한다.
 * 날짜는 DB 시계 기준이다 (운영 MySQL은 UTC. 앱 시간대와 섞이지 않게 "오늘"도 DB에 물어본다).
 *
 * <p>요청 하나의 원장 차감액 = 예약액 - 돌려준 금액 = 그 요청 원장 금액 합계의 부호 반대.
 * 호출 기록의 credits_charged와 비교해서 다르면 불일치로 센다. 서버가 죽어 남은 예약 환불로 끝난 요청은
 * 호출 기록이 없지만 차감액이 0이라 맞는 것으로 본다. 정산·환불이 아직 없는 예약은 pending으로 따로 센다.
 *
 * <p>여러 Pod가 같은 날을 동시에 처리하면 settlement_day의 기본키 때문에 한 쪽만 성공한다.
 */
@Component
public class DailySettlementJob {

    private static final Logger log = LoggerFactory.getLogger(DailySettlementJob.class);
    /** 오래 꺼져 있다 켜져도 한 번에 너무 많이 돌지 않게 */
    private static final int MAX_DAYS_PER_RUN = 60;

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StaleReservationRefunder refunder;
    private final MeterRegistry meters;

    public DailySettlementJob(JdbcClient jdbc, TransactionTemplate tx, StaleReservationRefunder refunder,
                              MeterRegistry meters) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.refunder = refunder;
        this.meters = meters;
    }

    /**
     * 켜지고 1분 뒤 첫 실행, 그 뒤 1시간마다.
     * 켜질 때 바로(ApplicationReadyEvent) 돌리지 않는 이유: Spring Boot는 그 이벤트의 리스너가 다 끝나야 readiness를
     * ACCEPTING_TRAFFIC으로 바꾼다. 오래 꺼져 있다 켜서 밀린 날이 많으면 그 시간만큼 Pod가 "준비 안 됨"으로 남아
     * 배포 시간과 복구 시간(RTO)에 그대로 더해진다 (#24 리뷰). 스케줄러 스레드에서 돌리면 요청 처리와 상관없이 돈다.
     */
    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "${tollgate.settlement.initial-delay:PT1M}")
    public void periodically() {
        runSafely();
    }

    private void runSafely() {
        try {
            List<DaySummary> done = settlePendingDays();
            if (!done.isEmpty()) {
                log.info("일별 정산 {}일 처리: {}", done.size(), done);
            }
        } catch (RuntimeException e) {
            // 정산이 실패해도 고객 요청 처리에는 영향이 없어야 한다. 다음 실행 때 다시 시도한다
            log.error("일별 정산 실패", e);
            meters.counter("tollgate.settlement.runs", "result", "error").increment();
        }
    }

    /** 아직 정산하지 않은 날을 오래된 날부터 어제까지 처리한다 */
    public List<DaySummary> settlePendingDays() {
        LocalDate today = jdbc.sql("SELECT CAST(CURRENT_TIMESTAMP AS DATE)").query(LocalDate.class).single();
        LocalDate from = nextDayToSettle();
        List<DaySummary> done = new ArrayList<>();
        if (from == null) {
            return done;
        }
        // 정산 전에 남은 예약을 한 번 더 정리해서, 죽은 요청이 pending으로 남지 않게 한다
        refunder.refundStaleReservations();
        for (LocalDate day = from; day.isBefore(today) && done.size() < MAX_DAYS_PER_RUN; day = day.plusDays(1)) {
            DaySummary summary = settleDay(day);
            if (summary != null) {
                done.add(summary);
            }
        }
        return done;
    }

    private LocalDate nextDayToSettle() {
        LocalDate last = jdbc.sql("SELECT MAX(settle_date) FROM settlement_day").query(LocalDate.class)
                .optional().orElse(null);
        if (last != null) {
            return last.plusDays(1);
        }
        return jdbc.sql("SELECT CAST(MIN(created_at) AS DATE) FROM credit_ledger").query(LocalDate.class)
                .optional().orElse(null);
    }

    /**
     * 하루를 정산한다. 이미 다른 곳에서 처리했으면 null.
     */
    public DaySummary settleDay(LocalDate day) {
        try {
            return tx.execute(status -> doSettleDay(day));
        } catch (DuplicateKeyException e) {
            log.info("{}는 이미 정산되었습니다", day);
            return null;
        }
    }

    private DaySummary doSettleDay(LocalDate day) {
        LocalDateTime start = day.atStartOfDay();
        LocalDateTime end = day.plusDays(1).atStartOfDay();

        // 그날 예약된 요청마다: 원장 차감액, 정산·환불 여부, 호출 기록의 차감액
        List<RequestRow> requests = jdbc.sql("""
                        SELECT r.customer_id, r.request_id,
                               -SUM(l.amount) AS ledger_charged,
                               SUM(CASE WHEN l.entry_type IN ('SETTLE', 'REFUND') THEN 1 ELSE 0 END) AS closed,
                               MAX(c.credits_charged) AS log_charged
                        FROM credit_ledger r
                        JOIN credit_ledger l ON l.request_id = r.request_id
                        LEFT JOIN llm_call_log c ON c.request_id = r.request_id
                        WHERE r.entry_type = 'RESERVE' AND r.created_at >= ? AND r.created_at < ?
                        GROUP BY r.customer_id, r.request_id""")
                .params(start, end)
                .query((rs, i) -> new RequestRow(rs.getLong("customer_id"), rs.getString("request_id"),
                        rs.getLong("ledger_charged"), rs.getInt("closed") > 0,
                        (Long) rs.getObject("log_charged", Long.class)))
                .list();

        Map<Long, CustomerDay> byCustomer = new TreeMap<>();
        List<String> mismatchIds = new ArrayList<>();
        for (RequestRow r : requests) {
            CustomerDay c = byCustomer.computeIfAbsent(r.customerId, CustomerDay::new);
            c.requests++;
            if (!r.closed) {
                c.pending++;
                continue;
            }
            c.charged += r.ledgerCharged;
            c.logCharged += r.logCharged == null ? 0 : r.logCharged;
            if (!Objects.equals(r.ledgerCharged, r.logCharged == null ? 0L : r.logCharged)) {
                c.mismatches++;
                mismatchIds.add(r.requestId);
            }
        }

        // 충전 합계와 캐시 적중 수 (원장 예약과 상관없는 것들)
        jdbc.sql("""
                        SELECT customer_id, SUM(amount) AS topped_up FROM credit_ledger
                        WHERE entry_type = 'CHARGE' AND created_at >= ? AND created_at < ?
                        GROUP BY customer_id""")
                .params(start, end)
                .query((rs, i) -> {
                    byCustomer.computeIfAbsent(rs.getLong("customer_id"), CustomerDay::new).toppedUp =
                            rs.getLong("topped_up");
                    return null;
                }).list();
        jdbc.sql("""
                        SELECT customer_id, COUNT(*) AS hits FROM llm_call_log
                        WHERE status = 'CACHE_HIT' AND created_at >= ? AND created_at < ?
                        GROUP BY customer_id""")
                .params(start, end)
                .query((rs, i) -> {
                    byCustomer.computeIfAbsent(rs.getLong("customer_id"), CustomerDay::new).cacheHits =
                            rs.getInt("hits");
                    return null;
                }).list();

        int mismatches = 0;
        int pending = 0;
        for (CustomerDay c : byCustomer.values()) {
            jdbc.sql("""
                            INSERT INTO daily_settlement (settle_date, customer_id, requests, credits_charged,
                                log_charged, credits_topped_up, cache_hits, mismatches, pending)
                            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                    .params(day, c.customerId, c.requests, c.charged, c.logCharged, c.toppedUp, c.cacheHits,
                            c.mismatches, c.pending)
                    .update();
            mismatches += c.mismatches;
            pending += c.pending;
        }
        jdbc.sql("""
                        INSERT INTO settlement_day (settle_date, customers, requests, mismatches, pending)
                        VALUES (?, ?, ?, ?, ?)""")
                .params(day, byCustomer.size(), requests.size(), mismatches, pending)
                .update();

        meters.counter("tollgate.settlement.runs", "result", "ok").increment();
        meters.counter("tollgate.settlement.mismatches").increment(mismatches);
        if (mismatches > 0) {
            log.warn("{} 정산 불일치 {}건 requestIds={}", day, mismatches,
                    mismatchIds.subList(0, Math.min(20, mismatchIds.size())));
        }
        if (pending > 0) {
            log.warn("{} 아직 정산·환불되지 않은 예약 {}건", day, pending);
        }
        return new DaySummary(day, byCustomer.size(), requests.size(), mismatches, pending);
    }

    /** 운영자 조회용 */
    public List<Map<String, Object>> customersOf(LocalDate day) {
        return jdbc.sql("""
                        SELECT customer_id, requests, credits_charged, log_charged, credits_topped_up, cache_hits,
                               mismatches, pending
                        FROM daily_settlement WHERE settle_date = ? ORDER BY customer_id""")
                .param(day).query().listOfRows();
    }

    public record DaySummary(LocalDate day, int customers, int requests, int mismatches, int pending) {
    }

    private record RequestRow(long customerId, String requestId, Long ledgerCharged, boolean closed,
                              Long logCharged) {
    }

    private static final class CustomerDay {
        final long customerId;
        int requests;
        long charged;
        long logCharged;
        long toppedUp;
        int cacheHits;
        int mismatches;
        int pending;

        CustomerDay(long customerId) {
            this.customerId = customerId;
        }
    }
}
