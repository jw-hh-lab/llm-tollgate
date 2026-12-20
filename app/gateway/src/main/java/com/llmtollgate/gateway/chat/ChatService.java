package com.llmtollgate.gateway.chat;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import com.llmtollgate.gateway.common.GatewayException;
import com.llmtollgate.gateway.config.GatewayProperties;
import com.llmtollgate.gateway.credit.CreditService;
import com.llmtollgate.gateway.credit.Pricing;
import com.llmtollgate.gateway.llm.LlmClient;
import com.llmtollgate.gateway.llm.LlmException;
import com.llmtollgate.gateway.llm.LlmRequest;
import com.llmtollgate.gateway.llm.LlmResult;
import com.llmtollgate.gateway.redis.RateLimiter;
import com.llmtollgate.gateway.redis.ResponseCache;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * 흐름도 5~7단계: 크레딧 예약 → LLM 호출 → 정산.
 *
 * <p>한 번에 받기({@link #complete})와 스트리밍({@link StreamingChatService})이 같은 예약·정산 규칙을 쓰도록
 * 준비({@link #reserve})와 마무리({@link #settleSuccess}, {@link #refundFailure}, {@link #settlePartial})를 나눠 두었다.
 *
 * <p>예비 모델 전환 (11/9 회의, 일정표 7~8주차): 모델을 고르지 않은(auto) 요청이 1순위 모델에서 첫 글자를 받기 전에
 * 다시 시도할 만한 이유로 실패하면, 예비 모델로 한 번만 다시 부른다. 첫 글자를 보낸 뒤에는 바꾸지 않는다
 * (고객이 이미 받은 글자와 다른 모델의 답이 섞이면 안 되므로). 전환하면 예비 모델 단가로 정산한다.
 */
@Service
public class ChatService {

    private static final Logger log = LoggerFactory.getLogger(ChatService.class);
    private static final String AUTO = "auto";

    private final List<LlmClient> clients;
    private final CreditService creditService;
    private final Pricing pricing;
    private final LlmCallLogRepository callLogRepository;
    private final GatewayProperties.Llm config;
    private final MeterRegistry meters;
    private final RateLimiter rateLimiter;
    private final ResponseCache cache;

    public ChatService(List<LlmClient> clients, CreditService creditService, Pricing pricing,
                       LlmCallLogRepository callLogRepository, GatewayProperties properties,
                       MeterRegistry meters, RateLimiter rateLimiter, ResponseCache cache) {
        this.clients = clients;
        this.creditService = creditService;
        this.pricing = pricing;
        this.callLogRepository = callLogRepository;
        this.config = properties.llm();
        this.meters = meters;
        this.rateLimiter = rateLimiter;
        this.cache = cache;
    }

    /**
     * 사용량 제한을 통과하고 모델·최대 토큰을 정한 상태 (아직 예약 전).
     *
     * @param fallbackModel 이 요청이 실패하면 바꿔 볼 모델. 전환 대상이 아니면 null
     */
    record Plan(long customerId, String requestId, String model, LlmRequest llmRequest, LlmClient client,
                String fallbackModel, long startNanos) {
    }

    /**
     * 예약까지 끝낸 호출 준비물.
     *
     * @param modelUsed    실제로 답하고 있는 모델 (전환하면 예비 모델로 바뀐다)
     * @param fallbackFrom 전환했다면 처음 시도한 모델
     */
    record Prepared(long customerId, String requestId, String model, LlmRequest llmRequest, LlmClient client,
                    String fallbackModel, long reserved, long startNanos,
                    AtomicReference<String> modelUsed, AtomicReference<String> fallbackFrom) {

        long elapsedMs() {
            return Duration.ofNanos(System.nanoTime() - startNanos).toMillis();
        }

        String used() {
            return modelUsed.get();
        }

        boolean fellBack() {
            return fallbackFrom.get() != null;
        }
    }

    /** 한 번에 받기 */
    public ChatCompletionResponse complete(long customerId, String requestId, ChatCompletionRequest request) {
        Plan plan = plan(customerId, requestId, request);
        var hit = cached(plan);
        if (hit.isPresent()) {
            return cacheHit(plan, hit.get());
        }
        Prepared p = reserve(plan);
        StringBuilder content = new StringBuilder();
        LlmResult result;
        try {
            result = callLlm(p, content::append);
        } catch (LlmException e) {
            // 고객이 아무것도 받지 못했으므로 예약액을 전부 돌려준다
            refundFailure(p, e);
            throw unavailable();
        } catch (RuntimeException e) {
            creditService.refund(customerId, requestId, p.reserved);
            throw e;
        }
        Settled s = settleSuccess(p, result);
        remember(p, content.toString(), result);
        return new ChatCompletionResponse(requestId, content.toString(), gatewayInfo(p, result, s));
    }

    // ---- 스트리밍과 함께 쓰는 단계들 ----

    /** 흐름도 2단계(사용량 제한) 후 모델·최대 토큰을 정한다. 한도를 넘으면 429 */
    Plan plan(long customerId, String requestId, ChatCompletionRequest request) {
        rateLimiter.check(customerId);
        boolean auto = request.model() == null || request.model().isBlank() || AUTO.equals(request.model());
        String model = resolveModel(request.model());
        int maxTokens = resolveMaxTokens(request.maxTokens());
        LlmRequest llmRequest = new LlmRequest(model,
                request.messages().stream().map(m -> new LlmRequest.Message(m.role(), m.content())).toList(),
                maxTokens);
        MDC.put("model", model);
        String fallback = auto && canFallBackFrom(model) ? config.fallbackModel() : null;
        return new Plan(customerId, requestId, model, llmRequest, clientFor(model), fallback, System.nanoTime());
    }

    /** 흐름도 4단계: 캐시 조회 */
    Optional<ResponseCache.CachedAnswer> cached(Plan plan) {
        return cache.get(plan.customerId(), plan.llmRequest());
    }

    /** 캐시 적중: LLM을 부르지 않고 차감도 하지 않는다. 적중률을 보기 위해 호출 기록은 남긴다 */
    ChatCompletionResponse cacheHit(Plan plan, ResponseCache.CachedAnswer answer) {
        long latencyMs = Duration.ofNanos(System.nanoTime() - plan.startNanos()).toMillis();
        callLogRepository.insert(new LlmCallLogRepository.CallLog(plan.requestId(), plan.customerId(), plan.model(),
                "CACHE_HIT", null, answer.inputTokens(), answer.outputTokens(), false, 0, 0, 0L, latencyMs, null));
        long remaining = creditService.balance(plan.customerId());
        return new ChatCompletionResponse(plan.requestId(), answer.content(),
                new ChatCompletionResponse.Gateway(plan.model(), false,
                        new ChatCompletionResponse.Tokens(answer.inputTokens(), answer.outputTokens()),
                        0, remaining, true, answer.finishReason()));
    }

    /**
     * 흐름도 5단계: 최대 비용을 예약한다. 잔액이 모자라면 402.
     * 전환 대상이면 두 모델 중 더 비싼 쪽 기준으로 잡아서, 전환해도 예약이 모자라지 않게 한다.
     */
    Prepared reserve(Plan plan) {
        long chars = plan.llmRequest().totalChars();
        int maxOut = plan.llmRequest().maxOutputTokens();
        long reserved = pricing.maxCost(plan.model(), chars, maxOut);
        if (plan.fallbackModel() != null) {
            reserved = Math.max(reserved, pricing.maxCost(plan.fallbackModel(), chars, maxOut));
        }
        creditService.reserve(plan.customerId(), plan.requestId(), reserved);
        return new Prepared(plan.customerId(), plan.requestId(), plan.model(), plan.llmRequest(), plan.client(),
                plan.fallbackModel(), reserved, plan.startNanos(),
                new AtomicReference<>(plan.model()), new AtomicReference<>());
    }

    /**
     * 흐름도 6단계: LLM 호출. 첫 글자 전에 다시 시도할 만한 이유로 실패하면 예비 모델로 한 번 더 부른다.
     * onText는 고객에게 글자를 넘기는 곳이라, 한 글자라도 넘겼으면 전환하지 않는다.
     */
    LlmResult callLlm(Prepared p, Consumer<String> onText) {
        AtomicBoolean sent = new AtomicBoolean();
        Consumer<String> tracking = text -> {
            sent.set(true);
            onText.accept(text);
        };
        try {
            return p.client().stream(p.llmRequest(), tracking);
        } catch (LlmException e) {
            if (p.fallbackModel() == null || sent.get() || !e.reason().retryable()) {
                throw e;
            }
            String to = p.fallbackModel();
            recordFailureMetrics(p.model(), e, p.elapsedMs());
            meters.counter("tollgate.llm.fallbacks", "from", p.model(), "to", to, "reason", e.reason().code())
                    .increment();
            log.warn("1순위 모델 실패로 예비 모델 전환 from={} to={} reason={}", p.model(), to, e.reason());
            p.fallbackFrom().set(p.model());
            p.modelUsed().set(to);
            MDC.put("model", to);
            return clientFor(to).stream(p.llmRequest().withModel(to), tracking);
        }
    }

    /** 정상 종료된 답을 캐시에 넣는다 (정산까지 끝난 답만). 예비 모델의 답은 넣지 않는다 (1순위 모델이 회복되면 그 답을 주려고) */
    void remember(Prepared p, String content, LlmResult result) {
        if (p.fellBack()) {
            return;
        }
        cache.put(p.customerId(), p.llmRequest(),
                new ResponseCache.CachedAnswer(content, result.inputTokens(), result.outputTokens(),
                        result.finishReason()));
    }

    record Settled(long charged, long remaining) {
    }

    /** 정상 종료: 실제로 답한 모델의 단가와 실제 사용량으로 정산 */
    Settled settleSuccess(Prepared p, LlmResult result) {
        String model = p.used();
        long latencyMs = p.elapsedMs();
        long cost = pricing.cost(model, result.inputTokens(), result.outputTokens());
        long charged = Math.min(cost, p.reserved());
        long remaining = creditService.settle(p.customerId(), p.requestId(), p.reserved(), cost);
        callLogRepository.insert(new LlmCallLogRepository.CallLog(p.requestId(), p.customerId(), model, "SUCCESS",
                null, result.inputTokens(), result.outputTokens(), result.usageEstimated(), p.reserved(), charged,
                result.firstTokenMs(), latencyMs, p.fallbackFrom().get()));
        Timer.builder("tollgate.llm.latency").tag("model", model).tag("outcome", "success")
                .register(meters).record(Duration.ofMillis(latencyMs));
        Timer.builder("tollgate.llm.first_token").tag("model", model)
                .register(meters).record(Duration.ofMillis(result.firstTokenMs()));
        meters.counter("tollgate.credits.charged", "model", model).increment(charged);
        log.info("LLM 호출 성공 input={} output={} charged={} firstTokenMs={} latencyMs={}",
                result.inputTokens(), result.outputTokens(), charged, result.firstTokenMs(), latencyMs);
        return new Settled(charged, remaining);
    }

    /** LLM 또는 우리 쪽 실패: 전액 환불 */
    Settled refundFailure(Prepared p, LlmException e) {
        String model = p.used();
        long latencyMs = p.elapsedMs();
        long remaining = creditService.refund(p.customerId(), p.requestId(), p.reserved());
        callLogRepository.insert(new LlmCallLogRepository.CallLog(p.requestId(), p.customerId(), model, "FAILED",
                e.reason().code(), null, null, false, p.reserved(), 0, null, latencyMs, p.fallbackFrom().get()));
        recordFailureMetrics(model, e, latencyMs);
        log.warn("LLM 호출 실패 reason={} receivedChars={} latencyMs={}", e.reason(), e.receivedChars(), latencyMs);
        return new Settled(0, remaining);
    }

    /**
     * 고객이 스트림 도중 연결을 끊음: 이미 보낸 만큼만 받는다 (API 명세·차감 규칙 v1).
     * 사용량 정보가 오기 전에 끊겼으므로 입력은 예약 때 쓴 글자 수, 출력은 보낸 글자 수를 토큰 수로 넉넉하게 추정한다.
     */
    Settled settlePartial(Prepared p, long sentChars, long firstTokenMs) {
        String model = p.used();
        long latencyMs = p.elapsedMs();
        long inputTokens = p.llmRequest().totalChars();
        long cost = pricing.cost(model, inputTokens, sentChars);
        long charged = Math.min(cost, p.reserved());
        long remaining = creditService.settle(p.customerId(), p.requestId(), p.reserved(), cost);
        callLogRepository.insert(new LlmCallLogRepository.CallLog(p.requestId(), p.customerId(), model,
                "CLIENT_CANCELLED", "client_disconnected", inputTokens, sentChars, true, p.reserved(), charged,
                firstTokenMs, latencyMs, p.fallbackFrom().get()));
        meters.counter("tollgate.stream.client_cancelled", "model", model).increment();
        meters.counter("tollgate.credits.charged", "model", model).increment(charged);
        log.info("고객이 스트림을 끊음 sentChars={} charged={} latencyMs={}", sentChars, charged, latencyMs);
        return new Settled(charged, remaining);
    }

    static ChatCompletionResponse.Gateway gatewayInfo(Prepared p, LlmResult result, Settled s) {
        return new ChatCompletionResponse.Gateway(p.used(), p.fellBack(),
                new ChatCompletionResponse.Tokens(result.inputTokens(), result.outputTokens()),
                s.charged, s.remaining, false, result.finishReason());
    }

    static GatewayException unavailable() {
        return new GatewayException(HttpStatus.SERVICE_UNAVAILABLE, "all_models_unavailable",
                "LLM 호출에 실패했습니다. 잠시 후 다시 시도해 주세요. 차감된 크레딧은 없습니다.");
    }

    /** 첫 글자를 기다릴 수 있는 가장 긴 시간 (전환하면 예비 모델의 첫 토큰 대기가 한 번 더 붙는다) */
    Duration maxFirstTokenWait() {
        Duration one = config.firstTokenTimeout();
        return config.fallbackEnabled() ? one.multipliedBy(2) : one;
    }

    private void recordFailureMetrics(String model, LlmException e, long latencyMs) {
        Timer.builder("tollgate.llm.latency").tag("model", model).tag("outcome", "failure")
                .register(meters).record(Duration.ofMillis(latencyMs));
        meters.counter("tollgate.llm.failures", "model", model, "reason", e.reason().code()).increment();
    }

    private boolean canFallBackFrom(String model) {
        String fallback = config.fallbackModel();
        return config.fallbackEnabled() && !fallback.equals(model) && pricing.supports(fallback)
                && clients.stream().anyMatch(c -> c.supports(fallback));
    }

    private String resolveModel(String requested) {
        String model = (requested == null || requested.isBlank() || AUTO.equals(requested))
                ? config.primaryModel()
                : requested;
        if (!pricing.supports(model) || clients.stream().noneMatch(c -> c.supports(model))) {
            throw GatewayException.invalidRequest("지원하지 않는 모델입니다: " + model);
        }
        return model;
    }

    private int resolveMaxTokens(Integer requested) {
        if (requested == null) {
            return config.defaultMaxTokens();
        }
        if (requested > config.maxTokensLimit()) {
            throw GatewayException.invalidRequest("max_tokens는 " + config.maxTokensLimit() + " 이하여야 합니다.");
        }
        return requested;
    }

    private LlmClient clientFor(String model) {
        return clients.stream().filter(c -> c.supports(model)).findFirst().orElseThrow();
    }
}
