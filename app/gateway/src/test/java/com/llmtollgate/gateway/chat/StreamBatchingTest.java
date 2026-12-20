package com.llmtollgate.gateway.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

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

    @Test
    void 첫_글자를_기다리는_스트림도_동시_스트림_수에_센다() throws Exception {
        GEMINI.behave(StubGeminiServer.delayBeforeHeaders(700));
        String key = customerService.create("gauge-wait", 100_000).apiKey();

        CompletableFuture<Integer> request = CompletableFuture.supplyAsync(() -> {
            try {
                return mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                                .contentType(MediaType.APPLICATION_JSON)
                                .content("{\"messages\":[{\"role\":\"user\",\"content\":\"wait\"}],\"max_tokens\":100,"
                                        + "\"stream\":true}"))
                        .andReturn().getResponse().getStatus();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        // 가짜 LLM이 0.7초 뒤에야 답하므로 (테스트의 첫 토큰 제한은 1초), 그 사이(첫 글자 전)에 1로 보여야 한다
        double seen = 0;
        long deadline = System.currentTimeMillis() + 600;
        while (System.currentTimeMillis() < deadline && seen == 0) {
            seen = meters.get("tollgate.stream.active").gauge().value();
            Thread.sleep(20);
        }
        assertThat(seen).isEqualTo(1);
        assertThat(request.get(10, TimeUnit.SECONDS)).isEqualTo(200);
        assertThat(meters.get("tollgate.stream.active").gauge().value()).isZero();
    }

    @Test
    void 첫_글자_전에_실패해도_동시_스트림_수가_0으로_돌아온다() throws Exception {
        GEMINI.behave(StubGeminiServer.status(500));
        String key = customerService.create("gauge-fail", 100_000).apiKey();

        mvc.perform(post("/v1/chat/completions").header("Authorization", "Bearer " + key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"messages\":[{\"role\":\"user\",\"content\":\"fail\"}],\"max_tokens\":100,"
                                + "\"stream\":true}"))
                .andExpect(status().isServiceUnavailable());

        assertThat(meters.get("tollgate.stream.active").gauge().value()).isZero();
    }

    @Test
    void 보낼_시간이_이미_지났으면_남은_시간은_음수가_아니라_0이다() {
        Duration interval = Duration.ofMillis(50);
        // 계산하는 사이에 60ms가 지나 이미 보낼 시간을 넘긴 경우: 음수면 "모아 둔 게 없음"으로 읽혀 글자가 묶였다
        assertThat(StreamingChatService.untilFlushNanos(true, interval, Duration.ofMillis(60).toNanos())).isZero();
        assertThat(StreamingChatService.untilFlushNanos(true, interval, Duration.ofMillis(20).toNanos()))
                .isEqualTo(Duration.ofMillis(30).toNanos());
        assertThat(StreamingChatService.untilFlushNanos(false, interval, 0)).isEqualTo(-1);
    }
}
