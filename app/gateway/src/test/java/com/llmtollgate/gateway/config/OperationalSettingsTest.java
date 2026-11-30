package com.llmtollgate.gateway.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.context.LifecycleProperties;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.llmtollgate.gateway.admin.CustomerService;
import com.llmtollgate.gateway.support.StubGeminiServer;

import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;

/**
 * 배포·모니터링과 맞물린 설정이 실제로 적용되는지 확인한다.
 * <ul>
 *   <li>종료 대기 50초: k8s terminationGracePeriodSeconds(60초) 안에서 스트림이 끝날 시간을 준다</li>
 *   <li>응답 시간 히스토그램: Grafana에서 p95를 그리려면 구간(bucket) 값이 있어야 한다</li>
 * </ul>
 */
@SpringBootTest
@AutoConfigureMockMvc
@AutoConfigureObservability // 테스트에서는 기본으로 꺼져 있는 Prometheus 지표 저장소를 켠다
@ActiveProfiles("test")
class OperationalSettingsTest {

    static final StubGeminiServer GEMINI = new StubGeminiServer();

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("tollgate.llm.gemini.base-url", GEMINI::baseUrl);
    }

    @AfterAll
    static void stop() {
        GEMINI.close();
    }

    @Autowired
    LifecycleProperties lifecycle;
    @Autowired
    PrometheusMeterRegistry prometheus;
    @Autowired
    MockMvc mvc;
    @Autowired
    CustomerService customerService;

    @Test
    void 종료할_때_진행_중인_요청을_50초까지_기다린다() {
        assertThat(lifecycle.getTimeoutPerShutdownPhase()).isEqualTo(Duration.ofSeconds(50));
    }

    @Test
    void LLM_응답_시간은_p95를_계산할_수_있게_구간별로_기록한다() throws Exception {
        String key = customerService.create("histogram", 100_000).apiKey();
        mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":50}"))
                .andExpect(status().isOk());

        // Prometheus가 긁어 가는 글자 그대로 확인한다 (구간은 Prometheus 같은 저장소에서만 나온다)
        String scrape = prometheus.scrape();
        assertThat(scrape)
                .contains("tollgate_llm_latency_seconds_bucket{")
                .contains("tollgate_llm_first_token_seconds_bucket{")
                .contains("http_server_requests_seconds_bucket{");
    }
}
