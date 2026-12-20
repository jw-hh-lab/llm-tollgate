package com.llmtollgate.gateway.chat;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.llmtollgate.gateway.credit.CreditService;
import com.llmtollgate.gateway.llm.LlmException;
import com.llmtollgate.gateway.llm.LlmResult;

import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;

/**
 * 스트리밍(SSE) 응답.
 *
 * <p>규칙 (11/9 회의, API 명세·차감 규칙 v1):
 * <ul>
 *   <li>첫 글자가 오기 전에는 응답 헤더를 보내지 않는다. 그래서 그 전에 실패하면 평범한 503 JSON으로 알릴 수 있다</li>
 *   <li>첫 글자 뒤의 실패는 상태 코드를 바꿀 수 없으므로 {@code event: error}로 알린다</li>
 *   <li>정상 종료는 {@code done} 이벤트에 사용량과 차감액을 담는다</li>
 *   <li>LLM이나 우리 쪽이 끊으면 전액 환불, 고객이 끊으면 보낸 만큼만 받는다</li>
 * </ul>
 *
 * <p>LLM 호출은 별도 가상 스레드가 하고, 조각을 큐로 넘긴다. 고객에게 쓰는 쪽은 요청을 받은 스레드다.
 * 고객이 끊으면 쓰기에서 IOException이 나고, 그때 LLM 쪽에 중단 신호를 보낸다.
 */
@Service
public class StreamingChatService {

    private static final Logger log = LoggerFactory.getLogger(StreamingChatService.class);

    private final ChatService chatService;
    private final CreditService creditService;
    private final ObjectMapper mapper;
    private final Duration firstEventLimit;
    private final Duration batchInterval;
    private final AtomicInteger activeStreams = new AtomicInteger();

    public StreamingChatService(ChatService chatService, CreditService creditService, ObjectMapper mapper,
                                MeterRegistry meters,
                                @Value("${tollgate.stream.batch-interval:0ms}") Duration batchInterval) {
        this.chatService = chatService;
        this.creditService = creditService;
        this.mapper = mapper;
        this.batchInterval = batchInterval;
        // 진행 중인 스트림 수. 스트림은 첫 글자를 기다리는 동안에도 요청 스레드 하나를 잡으므로,
        // Tomcat 스레드 한계(200)와 비교하려면 첫 글자 뒤가 아니라 요청 시작(예약)부터 끝까지 센다
        Gauge.builder("tollgate.stream.active", activeStreams, AtomicInteger::get)
                .description("진행 중인 스트림 수 (첫 글자 대기 포함)").register(meters);
        // LLM 클라이언트가 첫 토큰 시간 초과를 직접 지키므로, 이 값은 만일을 위한 안전장치다.
        // 예비 모델로 바꾸면 첫 토큰 대기가 한 번 더 붙으므로 그만큼 늘려 잡는다
        this.firstEventLimit = chatService.maxFirstTokenWait().plusSeconds(5);
    }

    // ---- 생산자(LLM) → 소비자(고객) 사이의 이벤트 ----

    sealed interface Event {
    }

    record Text(String text) implements Event {
    }

    record Done(LlmResult result) implements Event {
    }

    record Failed(LlmException error) implements Event {
    }

    record Crashed(RuntimeException error) implements Event {
    }

    /** 모아 둔 글자를 보낼 시간이 됐다는 신호 (큐에는 들어가지 않는다) */
    enum Tick implements Event {
        INSTANCE
    }

    /** 고객이 끊어서 LLM 읽기를 멈추라는 신호 */
    static final class Cancelled extends RuntimeException {
        Cancelled() {
            super(null, null, false, false);
        }
    }

    /**
     * 예약하고 LLM 호출을 시작한 뒤, 첫 이벤트가 올 때까지 기다린다.
     * 첫 이벤트가 실패면 전액 환불하고 503을 던진다 (아직 헤더를 보내지 않았으므로 가능).
     */
    public StreamSession start(long customerId, String requestId, ChatCompletionRequest request,
                               Consumer<ChatCompletionResponse> onSuccess, Runnable onFailure) {
        ChatService.Plan plan = chatService.plan(customerId, requestId, request);
        var hit = chatService.cached(plan);
        if (hit.isPresent()) {
            // 캐시 적중: LLM 없이 저장된 답을 조각 하나로 보낸다 (차감 0)
            return new StreamSession(chatService.cacheHit(plan, hit.get()), onSuccess);
        }
        // 여기서부터 스트림 하나로 센다. 첫 이벤트 전에 실패하면 아래 finally에서, 세션을 돌려주면 writeTo가 끝날 때 뺀다
        activeStreams.incrementAndGet();
        boolean handedOver = false;
        try {
            StreamSession session = startLlm(customerId, requestId, plan, onSuccess, onFailure);
            handedOver = true;
            return session;
        } finally {
            if (!handedOver) {
                activeStreams.decrementAndGet();
            }
        }
    }

    private StreamSession startLlm(long customerId, String requestId, ChatService.Plan plan,
                                   Consumer<ChatCompletionResponse> onSuccess, Runnable onFailure) {
        ChatService.Prepared p = chatService.reserve(plan);
        BlockingQueue<Event> queue = new LinkedBlockingQueue<>();
        AtomicBoolean cancelled = new AtomicBoolean();

        Thread.ofVirtual().name("llm-stream-" + requestId).start(() -> {
            try {
                LlmResult result = chatService.callLlm(p, text -> {
                    if (cancelled.get()) {
                        throw new Cancelled();
                    }
                    queue.add(new Text(text));
                });
                queue.add(new Done(result));
            } catch (Cancelled c) {
                // 고객이 떠났다. 정산은 쓰는 쪽에서 이미 했다
            } catch (LlmException e) {
                queue.add(new Failed(e));
            } catch (RuntimeException e) {
                queue.add(new Crashed(e));
            }
        });

        Event first;
        try {
            first = queue.poll(firstEventLimit.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            first = null;
        }
        if (first == null) {
            cancelled.set(true);
            first = new Failed(new LlmException(LlmException.Reason.FIRST_TOKEN_TIMEOUT, "첫 이벤트 대기 시간 초과"));
        }
        if (first instanceof Failed f) {
            chatService.refundFailure(p, f.error());
            throw ChatService.unavailable();
        }
        if (first instanceof Crashed c) {
            creditService.refund(customerId, requestId, p.reserved());
            throw c.error();
        }
        return new StreamSession(p, queue, cancelled, first, onSuccess, onFailure);
    }

    /** 첫 이벤트를 받은 스트림. {@link #writeTo}가 고객에게 끝까지 흘려보내고 정산까지 마친다 */
    public final class StreamSession {

        private final ChatService.Prepared p;
        private final BlockingQueue<Event> queue;
        private final AtomicBoolean cancelled;
        private final Event first;
        private final Consumer<ChatCompletionResponse> onSuccess;
        private final Runnable onFailure;
        private final long firstTokenMs;
        private final ChatCompletionResponse cachedResponse;

        /** 캐시 적중용 */
        private StreamSession(ChatCompletionResponse cachedResponse, Consumer<ChatCompletionResponse> onSuccess) {
            this.p = null;
            this.queue = null;
            this.cancelled = null;
            this.first = null;
            this.onSuccess = onSuccess;
            this.onFailure = () -> { };
            this.firstTokenMs = 0;
            this.cachedResponse = cachedResponse;
        }

        private StreamSession(ChatService.Prepared p, BlockingQueue<Event> queue, AtomicBoolean cancelled,
                              Event first, Consumer<ChatCompletionResponse> onSuccess, Runnable onFailure) {
            this.p = p;
            this.queue = queue;
            this.cancelled = cancelled;
            this.first = first;
            this.onSuccess = onSuccess;
            this.onFailure = onFailure;
            this.firstTokenMs = p.elapsedMs();
            this.cachedResponse = null;
        }

        public void writeTo(OutputStream out) {
            if (cachedResponse != null) {
                writeCached(out);
                return;
            }
            try {
                writeEvents(out);
            } finally {
                activeStreams.decrementAndGet(); // start()에서 센 것을 뺀다
            }
        }

        /**
         * 조각을 고객에게 흘려보낸다. batchInterval이 0이면 조각마다 바로 보내고, 0보다 크면 그 시간 동안 모아서 한 번에 보낸다.
         * 첫 조각은 모으지 않고 바로 보낸다 (첫 글자까지 걸리는 시간이 체감 속도라서).
         * 부분 정산은 실제로 보낸 글자 수(sentChars)로 하므로, 모아 두기만 하고 못 보낸 글자는 받지 않는다.
         */
        private void writeEvents(OutputStream out) throws RuntimeException {
            StringBuilder content = new StringBuilder();
            StringBuilder pending = new StringBuilder();
            long sentChars = 0;
            long lastFlushNanos = 0;
            boolean sentAny = false;
            boolean finished = false; // 정산·환불을 이미 했는지 (두 번 하지 않게)
            Event event = first;
            try {
                while (true) {
                    if (event instanceof Text t) {
                        content.append(t.text());
                        pending.append(t.text());
                        if (!sentAny || batchInterval.isZero()
                                || System.nanoTime() - lastFlushNanos >= batchInterval.toNanos()) {
                            sentChars += flush(out, pending);
                            lastFlushNanos = System.nanoTime();
                            sentAny = true;
                        }
                    } else if (event instanceof Tick) {
                        sentChars += flush(out, pending);
                        lastFlushNanos = System.nanoTime();
                    } else if (event instanceof Done d) {
                        sentChars += flush(out, pending);
                        ChatService.Settled s = chatService.settleSuccess(p, d.result());
                        finished = true;
                        chatService.remember(p, content.toString(), d.result());
                        ChatCompletionResponse.Gateway info = ChatService.gatewayInfo(p, d.result(), s);
                        onSuccess.accept(new ChatCompletionResponse(p.requestId(), content.toString(), info));
                        write(out, null, new DoneEvent(true, p.requestId(), info.modelUsed(), info.fallbackUsed(),
                                info.tokens(), info.creditsCharged(), info.creditsRemaining(), info.finishReason(),
                                false));
                        return;
                    } else if (event instanceof Failed f) {
                        ChatService.Settled s = chatService.refundFailure(p, f.error());
                        finished = true;
                        onFailure.run();
                        write(out, "error", new ErrorEvent(errorCode(f.error()),
                                "LLM 응답이 중간에 끊겼습니다. 차감된 크레딧은 없습니다.", 0, s.remaining()));
                        return;
                    } else if (event instanceof Crashed c) {
                        long remaining = creditService.refund(p.customerId(), p.requestId(), p.reserved());
                        finished = true;
                        onFailure.run();
                        log.error("스트리밍 중 처리하지 못한 오류", c.error());
                        write(out, "error", new ErrorEvent("internal_error",
                                "서버 내부 오류가 발생했습니다. 차감된 크레딧은 없습니다.", 0, remaining));
                        return;
                    }
                    event = next(untilFlushNanos(!pending.isEmpty(), batchInterval, System.nanoTime() - lastFlushNanos));
                }
            } catch (IOException clientGone) {
                cancelled.set(true);
                if (!finished) {
                    chatService.settlePartial(p, sentChars, firstTokenMs);
                    onFailure.run();
                }
            }
        }

        /** 모아 둔 글자를 한 조각으로 보낸다. 보낸 글자 수를 돌려준다 */
        private long flush(OutputStream out, StringBuilder pending) throws IOException {
            if (pending.isEmpty()) {
                return 0;
            }
            write(out, null, new DeltaEvent(pending.toString()));
            long n = pending.length();
            pending.setLength(0);
            return n;
        }
        private void writeCached(OutputStream out) {
            ChatCompletionResponse.Gateway info = cachedResponse.gateway();
            onSuccess.accept(cachedResponse);
            try {
                write(out, null, new DeltaEvent(cachedResponse.content()));
                write(out, null, new DoneEvent(true, cachedResponse.id(), info.modelUsed(), false, info.tokens(),
                        0, info.creditsRemaining(), info.finishReason(), true));
            } catch (IOException clientGone) {
                // 차감이 없으므로 정리할 것도 없다
            }
        }

        /**
         * 다음 이벤트를 기다린다.
         *
         * @param untilFlushNanos 모아 둔 글자가 있으면 보낼 때까지 남은 시간. 그 안에 이벤트가 없으면 {@link Tick}을 돌려준다.
         *                        모아 둔 글자가 없으면 음수
         */
        private Event next(long untilFlushNanos) {
            try {
                if (untilFlushNanos >= 0) {
                    Event e = queue.poll(untilFlushNanos, TimeUnit.NANOSECONDS);
                    return e != null ? e : Tick.INSTANCE;
                }
                // 생산자는 조각 사이 시간 초과를 스스로 지키므로 결국 이벤트를 넣는다. 그래도 무한 대기는 피한다
                Event e = queue.poll(5, TimeUnit.MINUTES);
                return e != null ? e
                        : new Failed(new LlmException(LlmException.Reason.IDLE_TIMEOUT, "스트림 대기 시간 초과"));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new Failed(new LlmException(LlmException.Reason.CONNECTION_FAILED, "중단됨"));
            }
        }
        private void write(OutputStream out, String eventName, Object payload) throws IOException {
            StringBuilder sb = new StringBuilder();
            if (eventName != null) {
                sb.append("event: ").append(eventName).append('\n');
            }
            sb.append("data: ").append(mapper.writeValueAsString(payload)).append("\n\n");
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            out.flush(); // 조각마다 바로 내보낸다
        }
    }

    /**
     * 모아 둔 글자를 보낼 때까지 남은 시간. 모아 둔 글자가 없으면 -1.
     * 보낼 시간이 이미 지났으면 0을 돌려줘 바로 Tick이 나오게 한다. 음수를 돌려주면 next()가 "모아 둔 게 없음"으로 읽어서,
     * 모아 둔 글자가 다음 조각이 올 때까지(최대 조각 사이 대기 15초) 묶인다 (#23 리뷰에서 찾은 버그)
     */
    static long untilFlushNanos(boolean hasPending, Duration batchInterval, long sinceLastFlushNanos) {
        if (!hasPending) {
            return -1;
        }
        return Math.max(0, batchInterval.toNanos() - sinceLastFlushNanos);
    }

    private static String errorCode(LlmException e) {
        return switch (e.reason()) {
            case IDLE_TIMEOUT -> "upstream_stalled";
            case FIRST_TOKEN_TIMEOUT -> "upstream_timeout";
            default -> "upstream_failed";
        };
    }

    record DeltaEvent(String delta) {
    }

    record DoneEvent(boolean done, String id, String modelUsed, boolean fallbackUsed, ChatCompletionResponse.Tokens tokens,
                     long creditsCharged, long creditsRemaining, String finishReason, boolean cacheHit) {
    }

    record ErrorEvent(String code, String message, long creditsCharged, long creditsRemaining) {
    }
}
