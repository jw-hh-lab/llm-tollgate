package com.llmtollgate.gateway.config;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * application.yml의 tollgate.* 설정.
 */
@ConfigurationProperties("tollgate")
public record GatewayProperties(String adminToken, Llm llm, Pricing pricing) {

    /**
     * @param fallbackModel 1순위 모델이 첫 글자 전에 실패하면 한 번 더 시도할 모델. 비우면 전환하지 않는다
     */
    public record Llm(
            String primaryModel,
            String fallbackModel,
            Duration connectTimeout,
            Duration firstTokenTimeout,
            Duration idleTimeout,
            int defaultMaxTokens,
            int maxTokensLimit,
            Gemini gemini,
            Bedrock bedrock) {

        public boolean fallbackEnabled() {
            return fallbackModel != null && !fallbackModel.isBlank();
        }
    }

    public record Gemini(String baseUrl, String apiKey, Integer thinkingBudget) {
    }

    /**
     * @param modelIds 우리 모델 이름 → Bedrock 모델 ID (서울 리전은 교차 리전 추론 프로필 ID를 쓴다)
     */
    public record Bedrock(String region, Map<String, String> modelIds) {
    }

    public record Pricing(Map<String, ModelPrice> models) {
    }

    /** 100만 토큰당 크레딧 */
    public record ModelPrice(long inputPerMillion, long outputPerMillion) {
    }
}
