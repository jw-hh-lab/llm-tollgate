-- 일별 정산 결과 (일정표 9~10주차). 날짜는 DB 시계 기준(운영 MySQL은 UTC)
-- settlement_day: 그날 정산을 끝냈다는 표시. 고객 활동이 없던 날도 한 줄 남겨서 다시 처리하지 않게 한다
CREATE TABLE settlement_day (
    settle_date  DATE        PRIMARY KEY,
    customers    INT         NOT NULL,
    requests     INT         NOT NULL,
    mismatches   INT         NOT NULL,
    pending      INT         NOT NULL,
    processed_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6)
);

-- 고객별 하루 합계. credits_charged는 원장 기준(예약 - 돌려준 금액), log_charged는 호출 기록 기준
-- 두 값이 다르거나, 한쪽에만 있는 요청 수를 mismatches에 센다
CREATE TABLE daily_settlement (
    settle_date     DATE   NOT NULL,
    customer_id     BIGINT NOT NULL,
    requests        INT    NOT NULL,
    credits_charged BIGINT NOT NULL,
    log_charged     BIGINT NOT NULL,
    credits_topped_up BIGINT NOT NULL,
    cache_hits      INT    NOT NULL,
    mismatches      INT    NOT NULL,
    pending         INT    NOT NULL,
    PRIMARY KEY (settle_date, customer_id)
);
