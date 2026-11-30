package com.llmtollgate.gateway.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmtollgate.gateway.admin.CustomerService;
import com.llmtollgate.gateway.support.StubGeminiServer;

import io.micrometer.core.instrument.MeterRegistry;

/**
 * 조각 모아 보내기(batch-interval)와 동시 스트림 수 지표를 확인한다.
 * 가짜 LLM이 조각 10개를 30ms 간격으로 보내고, 게이트웨이는 150ms씩 모아서 보낸다.
 */
@SpringBootTest(properties = "tollgate.stream.batch-interval=150ms")
@AutoConfigureMockMvc
@ActiveProfiles("test")
class StreamBatchingTest {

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
    MeterRegistry meters;

    @Test
    void 조각을_모아서_보내도_첫_조각은_바로_보내고_내용은_빠짐없이_같다() throws Exception {
        GEMINI.behave(StubGeminiServer.slowChunks(10, 30));
        String key = customerService.create("batching", 100_000).apiKey();

        String sse = mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":100,"
                                + "\"stream\":true}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        List<String> deltas = new ArrayList<>();
        boolean done = false;
        for (String line : sse.split("\n")) {
            if (!line.startsWith("data: ")) {
                continue;
            }
            JsonNode data = mapper.readTree(line.substring(6));
            if (data.has("delta")) {
                deltas.add(data.get("delta").asText());
            } else if (data.path("done").asBoolean()) {
                done = true;
            }
        }

        StringBuilder expected = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            expected.append("조각").append(i).append(' ');
        }
        assertThat(done).isTrue();
        assertThat(String.join("", deltas)).isEqualTo(expected.toString());
        assertThat(deltas.get(0)).isEqualTo("조각1 ");          // 첫 조각은 모으지 않는다
        assertThat(deltas.size()).isLessThan(10).isGreaterThan(1); // 나머지는 묶여서 줄어든다
    }

    @Test
    void 동시_스트림_수를_지표로_내보내고_끝나면_0으로_돌아온다() throws Exception {
        GEMINI.behave(StubGeminiServer::ok);
        String key = customerService.create("gauge", 100_000).apiKey();

        mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"hi\"}],\"max_tokens\":100,"
                                + "\"stream\":true}"))
                .andExpect(status().isOk());

        assertThat(meters.get("tollgate.stream.active").gauge().value()).isZero();
    }
}
