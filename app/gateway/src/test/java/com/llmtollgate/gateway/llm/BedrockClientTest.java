package com.llmtollgate.gateway.llm;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.llmtollgate.gateway.config.GatewayProperties;

import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;

/**
 * Bedrock은 테스트에서 실제로 부를 수 없어서, 요청 변환과 오류 분류만 확인한다.
 * 실제 호출은 배포 서버(EC2 역할에 Bedrock 권한 있음)에서 확인한다.
 */
class BedrockClientTest {

    private final BedrockClient client = new BedrockClient(new GatewayProperties(null,
            new GatewayProperties.Llm("gemini-3.1-flash-lite", "nova-micro", Duration.ofSeconds(1),
                    Duration.ofSeconds(1), Duration.ofSeconds(1), 1024, 4096, null,
                    new GatewayProperties.Bedrock("ap-northeast-2",
                            Map.of("nova-micro", "apac.amazon.nova-micro-v1:0"))),
            null));

    @Test
    void 우리_모델_이름을_Bedrock_모델_ID로_바꾸고_시스템_메시지는_따로_보낸다() {
        LlmRequest request = new LlmRequest("nova-micro", List.of(
                new LlmRequest.Message("system", "한국어로 답해"),
                new LlmRequest.Message("user", "안녕?"),
                new LlmRequest.Message("assistant", "안녕하세요"),
                new LlmRequest.Message("user", "날씨는?")), 200);

        ConverseStreamRequest r = client.toRequest(request);

        assertThat(client.supports("nova-micro")).isTrue();
        assertThat(client.supports("gemini-3.1-flash-lite")).isFalse();
        assertThat(r.modelId()).isEqualTo("apac.amazon.nova-micro-v1:0");
        assertThat(r.system()).hasSize(1);
        assertThat(r.system().get(0).text()).isEqualTo("한국어로 답해");
        assertThat(r.messages()).extracting(m -> m.role())
                .containsExactly(ConversationRole.USER, ConversationRole.ASSISTANT, ConversationRole.USER);
        assertThat(r.inferenceConfig().maxTokens()).isEqualTo(200);
    }

    @Test
    void Bedrock_오류를_전환_규칙에_맞게_분류한다() {
        assertThat(reasonOf(429)).isEqualTo(LlmException.Reason.RATE_LIMITED);
        assertThat(reasonOf(503)).isEqualTo(LlmException.Reason.UPSTREAM_5XX);
        assertThat(reasonOf(403)).isEqualTo(LlmException.Reason.AUTH_FAILED);
        assertThat(reasonOf(400)).isEqualTo(LlmException.Reason.BAD_REQUEST);
        assertThat(BedrockClient.toLlmException(SdkClientException.create("연결 안 됨"), 0).reason())
                .isEqualTo(LlmException.Reason.CONNECTION_FAILED);
    }

    private static LlmException.Reason reasonOf(int status) {
        return BedrockClient.toLlmException(AwsServiceException.builder().statusCode(status).message("x").build(), 0)
                .reason();
    }
}
