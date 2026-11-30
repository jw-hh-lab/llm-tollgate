package com.llmtollgate.gateway.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmtollgate.gateway.admin.CustomerService;
import com.llmtollgate.gateway.credit.Pricing;
import com.llmtollgate.gateway.support.StubGeminiServer;

/**
 * 예비 모델 전환 규칙을 확인한다.
 *
 * <p>실제 Bedrock을 부를 수 없어서, 예비 모델 자리에 다른 Gemini 모델(gemini-3.8-flash)을 넣고
 * 가짜 서버가 모델 이름(주소)에 따라 다르게 답하게 했다. 전환 규칙은 어느 공급자든 같은 코드를 탄다.
 */
@SpringBootTest(properties = {
        "tollgate.llm.primary-model=gemini-3.1-flash-lite",
        "tollgate.llm.fallback-model=gemini-3.8-flash"})
@AutoConfigureMockMvc
@ActiveProfiles("test")
class ModelFallbackTest {

    static final String PRIMARY = "gemini-3.1-flash-lite";
    static final String FALLBACK = "gemini-3.8-flash";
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
    MockMvc mvc;
    @Autowired
    ObjectMapper mapper;
    @Autowired
    CustomerService customerService;
    @Autowired
    Pricing pricing;
    @Autowired
    JdbcClient jdbc;

    @BeforeEach
    void reset() {
        GEMINI.resetCalls();
    }

    /** 1순위 모델 주소로 온 요청에는 primary 방식으로, 예비 모델에는 정상으로 답한다 */
    private void primaryBehaves(StubGeminiServer.Behavior primary) {
        GEMINI.behave((exchange, body) -> {
            if (exchange.getRequestURI().getPath().contains(PRIMARY)) {
                primary.handle(exchange, body);
            } else {
                StubGeminiServer.ok(exchange, body);
            }
        });
    }

    private ResultActions call(String key, String model, boolean stream) throws Exception {
        String modelJson = model == null ? "" : "\"model\":\"" + model + "\",";
        return mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{" + modelJson + "\"messages\":[{\"role\":\"user\",\"content\":\"안녕?\"}],"
                        + "\"max_tokens\":100,\"stream\":" + stream + "}"));
    }

    private Map<String, Object> callLog(String requestId) {
        return jdbc.sql("SELECT model, status, fallback_from FROM llm_call_log WHERE request_id = ?")
                .param(requestId).query().singleRow();
    }

    @Test
    void 일순위_모델이_첫_글자_전에_실패하면_예비_모델이_답하고_예비_모델_단가로_정산한다() throws Exception {
        primaryBehaves(StubGeminiServer.status(503));
        String key = customerService.create("fallback", 100_000).apiKey();

        JsonNode res = mapper.readTree(call(key, null, false).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString());

        assertThat(res.path("content").asText()).isEqualTo("안녕하세요");
        assertThat(res.at("/gateway/model_used").asText()).isEqualTo(FALLBACK);
        assertThat(res.at("/gateway/fallback_used").asBoolean()).isTrue();
        // 가짜 서버 사용량: 입력 10, 출력 4 + 생각 2
        assertThat(res.at("/gateway/credits_charged").asLong()).isEqualTo(pricing.cost(FALLBACK, 10, 6));
        assertThat(GEMINI.calls()).isEqualTo(2);

        Map<String, Object> row = callLog(res.path("id").asText());
        assertThat(row).containsEntry("model", FALLBACK).containsEntry("status", "SUCCESS")
                .containsEntry("fallback_from", PRIMARY);
    }

    @Test
    void 첫_토큰_시간_초과도_전환한다() throws Exception {
        primaryBehaves(StubGeminiServer.delayBeforeHeaders(3_000)); // 테스트 첫 토큰 대기는 1초
        String key = customerService.create("fallback-timeout", 100_000).apiKey();

        call(key, null, false).andExpect(status().isOk());
        assertThat(GEMINI.calls()).isEqualTo(2);
    }

    @Test
    void 고객이_모델을_직접_고르면_전환하지_않는다() throws Exception {
        primaryBehaves(StubGeminiServer.status(503));
        String key = customerService.create("explicit", 100_000).apiKey();

        call(key, PRIMARY, false).andExpect(status().isServiceUnavailable());
        assertThat(GEMINI.calls()).isEqualTo(1);
    }

    @Test
    void 요청_자체가_잘못된_실패는_전환하지_않는다() throws Exception {
        primaryBehaves(StubGeminiServer.status(400)); // 다른 모델에 보내도 똑같이 실패한다
        String key = customerService.create("bad-request", 100_000).apiKey();

        call(key, null, false).andExpect(status().isServiceUnavailable());
        assertThat(GEMINI.calls()).isEqualTo(1);
    }

    @Test
    void 첫_글자를_받은_뒤의_실패는_전환하지_않고_전액_환불한다() throws Exception {
        primaryBehaves(StubGeminiServer.stallAfterFirstChunk(3_000)); // 조각 사이 대기 1초를 넘김
        String key = customerService.create("after-first", 100_000).apiKey();

        call(key, null, false).andExpect(status().isServiceUnavailable());
        assertThat(GEMINI.calls()).isEqualTo(1);
    }

    @Test
    void 스트림도_첫_글자_전이면_전환하고_done_이벤트에_전환_여부를_담는다() throws Exception {
        primaryBehaves(StubGeminiServer.status(503));
        String key = customerService.create("fallback-stream", 100_000).apiKey();

        String sse = call(key, null, true).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(sse).contains("\"delta\":\"안녕\"")
                .contains("\"model_used\":\"" + FALLBACK + "\"")
                .contains("\"fallback_used\":true");
        assertThat(GEMINI.calls()).isEqualTo(2);
    }

    @Test
    void 예비_모델까지_실패하면_503이고_전액_환불한다() throws Exception {
        GEMINI.behave(StubGeminiServer.status(503));
        var customer = customerService.create("both-fail", 100_000);

        call(customer.apiKey(), null, false).andExpect(status().isServiceUnavailable());
        assertThat(GEMINI.calls()).isEqualTo(2);
        assertThat(jdbc.sql("SELECT balance FROM credit_account WHERE customer_id = ?")
                .param(customer.customerId()).query(Long.class).single()).isEqualTo(100_000L);
    }
}
