-- 예비 모델 전환 기록: 1순위 모델이 첫 글자 전에 실패해 예비 모델이 답했으면 처음 시도한 모델 이름을 남긴다
-- (model 칸은 실제로 답한 모델. 요청 하나에 기록 한 줄이라는 규칙은 그대로)
ALTER TABLE llm_call_log ADD COLUMN fallback_from VARCHAR(64) NULL;
