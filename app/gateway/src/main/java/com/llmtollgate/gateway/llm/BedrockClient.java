package com.llmtollgate.gateway.llm;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.stereotype.Component;

import com.llmtollgate.gateway.config.GatewayProperties;

import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrockruntime.BedrockRuntimeAsyncClient;
import software.amazon.awssdk.services.bedrockruntime.model.ContentBlock;
import software.amazon.awssdk.services.bedrockruntime.model.ConversationRole;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamRequest;
import software.amazon.awssdk.services.bedrockruntime.model.ConverseStreamResponseHandler;
import software.amazon.awssdk.services.bedrockruntime.model.InferenceConfiguration;
import software.amazon.awssdk.services.bedrockruntime.model.Message;
import software.amazon.awssdk.services.bedrockruntime.model.SystemContentBlock;

/**
 * Amazon Bedrock 스트리밍 호출 (ConverseStream). 예비 모델 Nova Micro용.
 *
 * <p>인증은 키 없이 AWS 기본 방식(EC2 역할)을 쓴다. 클라이언트는 처음 호출할 때 만든다.
 * 그래서 예비 모델을 한 번도 안 쓰는 테스트·로컬 실행에서는 AWS 설정이 없어도 된다.
 *
 * <p>SDK는 조각을 자기 스레드에서 넘겨주므로, 조각을 큐에 넣고 호출한 스레드가 꺼내면서 시간 초과를 잰다.
 * {@link GeminiClient}와 같은 규칙이다 (첫 토큰 대기, 조각 사이 대기). onText는 항상 호출한 스레드에서 불린다.
 */
@Component
public class BedrockClient implements LlmClient, DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(BedrockClient.class);

    private final GatewayProperties.Llm config;
    private volatile BedrockRuntimeAsyncClient client;

    public BedrockClient(GatewayProperties properties) {
        this.config = properties.llm();
    }

    @Override
    public boolean supports(String model) {
        return modelIds().containsKey(model);
    }

    // ---- SDK 스레드 → 호출한 스레드 ----
    private sealed interface Event {
    }

    private record Text(String text) implements Event {
    }

    private record Usage(long input, long output) implements Event {
    }

    private record Stop(String reason) implements Event {
    }

    private record Done() implements Event {
    }

    private record Failed(Throwable error) implements Event {
    }

    @Override
    public LlmResult stream(LlmRequest request, Consumer<String> onText) {
        long startNanos = System.nanoTime();
        BlockingQueue<Event> queue = new LinkedBlockingQueue<>();

        ConverseStreamResponseHandler handler = ConverseStreamResponseHandler.builder()
                .subscriber(ConverseStreamResponseHandler.Visitor.builder()
                        .onContentBlockDelta(e -> {
                            String text = e.delta().text();
                            if (text != null && !text.isEmpty()) {
                                queue.add(new Text(text));
                            }
                        })
                        .onMetadata(m -> {
                            if (m.usage() != null) {
                                queue.add(new Usage(m.usage().inputTokens(), m.usage().outputTokens()));
                            }
                        })
                        .onMessageStop(s -> queue.add(new Stop(s.stopReasonAsString())))
                        .build())
                .onError(e -> queue.add(new Failed(e)))
                .onComplete(() -> queue.add(new Done()))
                .build();

        CompletableFuture<Void> call;
        try {
            call = client().converseStream(toRequest(request), handler);
        } catch (SdkClientException e) {
            throw new LlmException(LlmException.Reason.CONNECTION_FAILED, "Bedrock 연결 실패: " + e.getMessage());
        }
        call.whenComplete((ok, error) -> {
            if (error != null) {
                queue.add(new Failed(error));
            }
        });

        long firstTokenMs = -1;
        long receivedChars = 0;
        long inputTokens = -1;
        long outputTokens = -1;
        String finishReason = null;
        try {
            while (true) {
                Duration wait = firstTokenMs < 0
                        ? config.firstTokenTimeout().minus(Duration.ofNanos(System.nanoTime() - startNanos))
                        : config.idleTimeout();
                Event event = queue.poll(Math.max(wait.toMillis(), 0), TimeUnit.MILLISECONDS);
                if (event == null) {
                    LlmException.Reason reason = firstTokenMs < 0
                            ? LlmException.Reason.FIRST_TOKEN_TIMEOUT
                            : LlmException.Reason.IDLE_TIMEOUT;
                    throw new LlmException(reason, reason.code(), receivedChars);
                }
                if (event instanceof Text t) {
                    if (firstTokenMs < 0) {
                        firstTokenMs = Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
                    }
                    receivedChars += t.text().length();
                    onText.accept(t.text());
                } else if (event instanceof Usage u) {
                    inputTokens = u.input();
                    outputTokens = u.output();
                } else if (event instanceof Stop s) {
                    finishReason = s.reason();
                } else if (event instanceof Failed f) {
                    throw toLlmException(f.error(), receivedChars);
                } else if (event instanceof Done) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new LlmException(LlmException.Reason.CONNECTION_FAILED, "호출이 중단되었습니다.", receivedChars);
        } finally {
            call.cancel(true); // 시간 초과·고객 이탈로 빠져나올 때 Bedrock 읽기를 멈춘다 (정상 종료면 아무 일 없음)
        }

        if (firstTokenMs < 0 && finishReason == null) {
            throw new LlmException(LlmException.Reason.EMPTY_RESPONSE, "빈 응답");
        }
        boolean estimated = inputTokens < 0;
        if (estimated) {
            log.warn("Bedrock 사용량 정보가 없어 글자 수로 추정합니다.");
            inputTokens = request.totalChars();
            outputTokens = receivedChars;
        }
        return new LlmResult(request.model(), inputTokens, outputTokens, estimated, finishReason,
                Math.max(firstTokenMs, 0));
    }

    ConverseStreamRequest toRequest(LlmRequest request) {
        List<Message> messages = new ArrayList<>();
        List<SystemContentBlock> system = new ArrayList<>();
        for (LlmRequest.Message m : request.messages()) {
            if ("system".equals(m.role())) {
                system.add(SystemContentBlock.fromText(m.content()));
                continue;
            }
            messages.add(Message.builder()
                    .role("assistant".equals(m.role()) ? ConversationRole.ASSISTANT : ConversationRole.USER)
                    .content(ContentBlock.fromText(m.content()))
                    .build());
        }
        ConverseStreamRequest.Builder builder = ConverseStreamRequest.builder()
                .modelId(modelIds().get(request.model()))
                .messages(messages)
                .inferenceConfig(InferenceConfiguration.builder().maxTokens(request.maxOutputTokens()).build());
        if (!system.isEmpty()) {
            builder.system(system);
        }
        return builder.build();
    }

    static LlmException toLlmException(Throwable error, long receivedChars) {
        Throwable e = error instanceof CompletionException && error.getCause() != null ? error.getCause() : error;
        if (e instanceof LlmException le) {
            return le;
        }
        if (e instanceof SdkServiceException s) {
            int status = s.statusCode();
            LlmException.Reason reason = status == 429 ? LlmException.Reason.RATE_LIMITED
                    : (status == 401 || status == 403) ? LlmException.Reason.AUTH_FAILED
                    : status >= 500 ? LlmException.Reason.UPSTREAM_5XX
                    : status == 0 ? LlmException.Reason.UPSTREAM_5XX // 스트림 도중 오류 이벤트는 상태 코드가 없다
                    : LlmException.Reason.BAD_REQUEST;
            log.warn("Bedrock 오류 status={} code={} message={}", status,
                    s instanceof AwsServiceException a && a.awsErrorDetails() != null ? a.awsErrorDetails().errorCode() : null,
                    s.getMessage());
            return new LlmException(reason, "Bedrock 오류 " + status, receivedChars);
        }
        return new LlmException(LlmException.Reason.CONNECTION_FAILED, "Bedrock 연결 실패: " + e.getMessage(),
                receivedChars);
    }

    private Map<String, String> modelIds() {
        return config.bedrock() == null || config.bedrock().modelIds() == null
                ? Map.of()
                : config.bedrock().modelIds();
    }

    private BedrockRuntimeAsyncClient client() {
        BedrockRuntimeAsyncClient c = client;
        if (c == null) {
            synchronized (this) {
                if (client == null) {
                    client = BedrockRuntimeAsyncClient.builder()
                            .region(Region.of(config.bedrock().region()))
                            .build();
                }
                c = client;
            }
        }
        return c;
    }

    @Override
    public void destroy() {
        if (client != null) {
            client.close();
        }
    }
}
