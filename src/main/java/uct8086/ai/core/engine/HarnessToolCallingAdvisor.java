package uct8086.ai.core.engine;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import org.jspecify.annotations.NonNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import org.springframework.ai.chat.client.ChatClientMessageAggregator;
import org.springframework.ai.chat.client.ChatClientRequest;
import org.springframework.ai.chat.client.ChatClientResponse;
import org.springframework.ai.chat.client.advisor.ToolCallingAdvisor;
import org.springframework.ai.chat.client.advisor.api.CallAdvisorChain;
import org.springframework.ai.chat.client.advisor.api.StreamAdvisorChain;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.model.tool.ToolExecutionEligibilityChecker;
import org.springframework.ai.model.tool.ToolExecutionResult;
import org.springframework.ai.model.tool.internal.ToolCallReactiveContextHolder;
import uct8086.ai.metrics.HarnessObservabilityMetrics;

/**
 * Custom agent-loop advisor extending Spring AI's {@link ToolCallingAdvisor}.
 *
 * <p>In addition to capturing turn counts and tool-call records (exposed via
 * {@link ChatClientResponse#context()}), this advisor implements the production
 * loop-control guarantees that Spring AI's own loop does not provide:
 *
 * <ul>
 *   <li><b>Hard limits</b> via {@link AgentLoopGuard}: {@code max-turns},
 *       {@code max-tool-calls}, per-request token and cost budgets. When a model round
 *       would exceed {@code max-turns}, or a budget is exceeded after a round, the loop
 *       stops before executing any tool calls from that round and before any further
 *       model call. Tool calls beyond {@code max-tool-calls} are refused inside
 *       {@link TraceContextToolCallback}; the loop then stops instead of calling the
 *       model again.</li>
 *   <li><b>Bounded retries</b> via {@link ModelRetryPolicy}: synchronous rounds retry
 *       retryable provider errors with exponential backoff; streaming rounds retry only
 *       while no chunk has been emitted for that round (never duplicating output).</li>
 * </ul>
 *
 * <p>The loop mirrors Spring AI 2.0 {@code ToolCallingAdvisor}'s call/stream mechanics
 * (tool-call recursion, message aggregation, returnDirect handling, boundedElastic tool
 * execution) so existing behavior is preserved when no limit is hit.
 *
 * @author uct8086
 */
public class HarnessToolCallingAdvisor extends ToolCallingAdvisor {

    private static final Logger log = LoggerFactory.getLogger(HarnessToolCallingAdvisor.class);

    private static final ChatClientMessageAggregator CHAT_CLIENT_MESSAGE_AGGREGATOR =
            new ChatClientMessageAggregator();

    /** Context key for {@code List<ToolCallRecord>} in {@link ChatClientResponse#context()}. */
    public static final String CONTEXT_TOOL_CALL_RECORDS = "uct8086.toolCallRecords";

    /** Context key for turn counter ({@code int[1]}) in {@link ChatClientResponse#context()}. */
    public static final String CONTEXT_TURNS = "uct8086.turns";

    /** Optional shared per-request counters (model turns + tool callback invocations). */
    private final AgentLoopStats stats;

    private final AgentLoopGuard guard;
    private final ModelRetryPolicy retryPolicy;
    private final BooleanSupplier cancelled;
    private final ToolExecutionEligibilityChecker eligibilityChecker;
    private final HarnessObservabilityMetrics metrics;

    public HarnessToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      ToolExecutionEligibilityChecker toolExecutionEligibilityChecker,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled) {
        this(toolCallingManager, toolExecutionEligibilityChecker, advisorOrder,
                conversationHistoryEnabled, null, null, null, null, null);
    }

    public HarnessToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      ToolExecutionEligibilityChecker toolExecutionEligibilityChecker,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled,
                                      AgentLoopStats stats) {
        this(toolCallingManager, toolExecutionEligibilityChecker, advisorOrder,
                conversationHistoryEnabled, stats, null, null, null, null);
    }

    /**
     * Convenience constructor with default {@link ToolExecutionEligibilityChecker}.
     */
    public HarnessToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled) {
        this(toolCallingManager, advisorOrder, conversationHistoryEnabled, null);
    }

    public HarnessToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled,
                                      AgentLoopStats stats) {
        this(toolCallingManager,
              DEFAULT_TOOL_EXECUTION_ELIGIBILITY_CHECKER,
              advisorOrder,
              conversationHistoryEnabled,
              stats, null, null, null, null);
    }

    /**
     * Production constructor with loop guard, retry policy and cancellation check.
     */
    public HarnessToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled,
                                      AgentLoopStats stats,
                                      AgentLoopGuard guard,
                                      ModelRetryPolicy retryPolicy,
                                      BooleanSupplier cancelled) {
        this(toolCallingManager, DEFAULT_TOOL_EXECUTION_ELIGIBILITY_CHECKER, advisorOrder,
                conversationHistoryEnabled, stats, guard, retryPolicy, cancelled, null);
    }

    /**
     * Production constructor with loop guard, retry policy, cancellation check and
     * observability metrics (model retry outcomes).
     */
    public HarnessToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled,
                                      AgentLoopStats stats,
                                      AgentLoopGuard guard,
                                      ModelRetryPolicy retryPolicy,
                                      BooleanSupplier cancelled,
                                      HarnessObservabilityMetrics metrics) {
        this(toolCallingManager, DEFAULT_TOOL_EXECUTION_ELIGIBILITY_CHECKER, advisorOrder,
                conversationHistoryEnabled, stats, guard, retryPolicy, cancelled, metrics);
    }

    private HarnessToolCallingAdvisor(ToolCallingManager toolCallingManager,
                                      ToolExecutionEligibilityChecker toolExecutionEligibilityChecker,
                                      int advisorOrder,
                                      boolean conversationHistoryEnabled,
                                      AgentLoopStats stats,
                                      AgentLoopGuard guard,
                                      ModelRetryPolicy retryPolicy,
                                      BooleanSupplier cancelled,
                                      HarnessObservabilityMetrics metrics) {
        super(toolCallingManager, toolExecutionEligibilityChecker, advisorOrder, conversationHistoryEnabled);
        this.stats = stats;
        this.guard = guard != null ? guard : AgentLoopGuard.unlimited(stats);
        this.retryPolicy = retryPolicy;
        this.cancelled = cancelled != null ? cancelled : this.guard::isCancelled;
        this.eligibilityChecker = toolExecutionEligibilityChecker;
        this.metrics = metrics;
    }

    @Override
    public @NonNull String getName() {
        return "HarnessToolCallingAdvisor";
    }

    // -------------------------------------------------------------------------
    // Sync (blocking) loop
    // -------------------------------------------------------------------------

    @Override
    public ChatClientResponse adviseCall(ChatClientRequest chatClientRequest, CallAdvisorChain callAdvisorChain) {
        ChatOptions options = chatClientRequest.prompt().getOptions();
        if (!(options instanceof ToolCallingChatOptions toolCallingChatOptions)) {
            return callAdvisorChain.nextCall(chatClientRequest);
        }

        ChatClientRequest initialized = this.doInitializeLoop(chatClientRequest, callAdvisorChain);
        List<Message> instructions = initialized.prompt().getInstructions();
        ChatClientResponse chatClientResponse = null;

        while (true) {
            if (!this.guard.beginModelCall()) {
                break;
            }
            ChatClientRequest processedRequest = ChatClientRequest.builder()
                    .prompt(new Prompt(instructions, toolCallingChatOptions))
                    .context(initialized.context())
                    .build();
            processedRequest = this.doBeforeCall(processedRequest, callAdvisorChain);

            chatClientResponse = this.callRoundWithRetry(callAdvisorChain, processedRequest);

            ChatResponse chatResponse = chatClientResponse.chatResponse();
            this.recordRound(chatResponse);
            chatClientResponse = this.doAfterCall(chatClientResponse, callAdvisorChain);
            chatResponse = chatClientResponse.chatResponse();

            boolean hasToolCalls = this.eligibilityChecker.isToolCallResponse(chatResponse);
            this.guard.afterModelResponse(hasToolCalls);
            if (this.guard.isLimitReached()) {
                break;
            }
            if (!hasToolCalls) {
                break;
            }

            ToolExecutionResult toolExecutionResult =
                    this.toolCallingManager.executeToolCalls(processedRequest.prompt(), chatResponse);
            if (this.guard.isLimitReached()) {
                // max-tool-calls was hit while executing this batch; do not call the model again.
                break;
            }
            if (toolExecutionResult.returnDirect()) {
                chatClientResponse = chatClientResponse.mutate()
                        .chatResponse(ChatResponse.builder()
                                .from(chatResponse)
                                .generations(ToolExecutionResult.buildGenerations(toolExecutionResult))
                                .build())
                        .build();
                break;
            }
            instructions = this.doGetNextInstructionsForToolCall(processedRequest,
                    chatClientResponse, toolExecutionResult);
        }

        return this.doFinalizeLoop(chatClientResponse, callAdvisorChain);
    }

    private ChatClientResponse callRoundWithRetry(CallAdvisorChain callAdvisorChain,
                                                  ChatClientRequest processedRequest) {
        int attempt = 0;
        int retries = 0;
        while (true) {
            try {
                ChatClientResponse response = callAdvisorChain.copy(this).nextCall(processedRequest);
                if (retries > 0) {
                    recordModelRetry("success");
                }
                return response;
            } catch (RuntimeException e) {
                if (this.retryPolicy == null
                        || !this.retryPolicy.canRetry(e, attempt, this.cancelled.getAsBoolean())) {
                    if (this.retryPolicy != null) {
                        recordModelRetry(retries > 0 ? "exhausted" : "not_retryable");
                    }
                    throw e;
                }
                retries++;
                long delay = this.retryPolicy.delayForAttempt(attempt);
                log.warn("[MODEL-RETRY] sync attempt={} maxRetries={} delayMs={} error={}",
                        attempt + 1, this.retryPolicy.maxRetries(), delay, e.getMessage());
                try {
                    this.retryPolicy.sleep(delay);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new CancellationException("model call retry interrupted");
                }
                if (this.cancelled.getAsBoolean()) {
                    throw new CancellationException("model call retry cancelled");
                }
                attempt++;
            }
        }
    }

    private void recordRound(ChatResponse chatResponse) {
        if (chatResponse == null) {
            return;
        }
        TokenUsageView usage = TokenUsageView.of(chatResponse);
        String text = extractText(chatResponse);
        this.guard.recordModelUsage(usage.inputTokens(), usage.outputTokens(), text);
        this.guard.appendText(text);
    }

    // -------------------------------------------------------------------------
    // Streaming loop
    // -------------------------------------------------------------------------

    @Override
    public Flux<ChatClientResponse> adviseStream(ChatClientRequest chatClientRequest,
                                                 StreamAdvisorChain streamAdvisorChain) {
        ChatOptions options = chatClientRequest.prompt().getOptions();
        if (!(options instanceof ToolCallingChatOptions toolCallingChatOptions)) {
            return streamAdvisorChain.nextStream(chatClientRequest);
        }
        ChatClientRequest initialized = this.doInitializeLoopStream(chatClientRequest, streamAdvisorChain);
        return this.internalStream(streamAdvisorChain, initialized, toolCallingChatOptions,
                initialized.prompt().getInstructions());
    }

    private Flux<ChatClientResponse> internalStream(StreamAdvisorChain streamAdvisorChain,
                                                    ChatClientRequest originalRequest,
                                                    ToolCallingChatOptions toolCallingChatOptions,
                                                    List<Message> instructions) {
        return Flux.deferContextual(contextView -> {
            if (!this.guard.beginModelCall()) {
                return Flux.empty();
            }
            ChatClientRequest processedRequest = ChatClientRequest.builder()
                    .prompt(new Prompt(instructions, toolCallingChatOptions))
                    .context(originalRequest.context())
                    .build();
            processedRequest = this.doBeforeStream(processedRequest, streamAdvisorChain);
            final ChatClientRequest finalRequest = processedRequest;

            Flux<ChatClientResponse> responseFlux = this.streamRoundWithRetry(streamAdvisorChain, finalRequest);
            return this.streamWithToolCallResponses(responseFlux, finalRequest, streamAdvisorChain,
                    originalRequest, toolCallingChatOptions);
        });
    }

    private Flux<ChatClientResponse> streamRoundWithRetry(StreamAdvisorChain streamAdvisorChain,
                                                          ChatClientRequest processedRequest) {
        if (this.retryPolicy == null || !this.retryPolicy.isEnabled()
                || this.retryPolicy.maxRetries() <= 0) {
            return streamAdvisorChain.copy(this).nextStream(processedRequest);
        }
        return this.streamWithRetryAttempt(streamAdvisorChain, processedRequest, 0,
                new AtomicBoolean(false), new AtomicBoolean(false), new AtomicBoolean(false));
    }

    private Flux<ChatClientResponse> streamWithRetryAttempt(StreamAdvisorChain streamAdvisorChain,
                                                            ChatClientRequest processedRequest,
                                                            int attempt,
                                                            AtomicBoolean emitted,
                                                            AtomicBoolean retried,
                                                            AtomicBoolean successRecorded) {
        Supplier<Flux<ChatClientResponse>> call =
                () -> streamAdvisorChain.copy(this).nextStream(processedRequest);
        return call.get()
                .doOnNext(response -> {
                    emitted.set(true);
                    if (retried.get() && successRecorded.compareAndSet(false, true)) {
                        recordModelRetry("success");
                    }
                })
                .onErrorResume(error -> {
                    if (emitted.get() || !this.retryPolicy.canRetry(error, attempt,
                            this.cancelled.getAsBoolean())) {
                        recordModelRetry(attempt > 0 || retried.get() ? "exhausted" : "not_retryable");
                        return Flux.error(error);
                    }
                    retried.set(true);
                    long delay = this.retryPolicy.delayForAttempt(attempt);
                    log.warn("[MODEL-RETRY] stream attempt={} maxRetries={} delayMs={} error={}",
                            attempt + 1, this.retryPolicy.maxRetries(), delay, error.getMessage());
                    if (delay <= 0) {
                        return Flux.defer(() -> this.streamWithRetryAttempt(streamAdvisorChain,
                                processedRequest, attempt + 1, emitted, retried, successRecorded));
                    }
                    return Mono.delay(Duration.ofMillis(delay))
                            .thenMany(Flux.defer(() -> this.streamWithRetryAttempt(streamAdvisorChain,
                                    processedRequest, attempt + 1, emitted, retried, successRecorded)));
                });
    }

    private void recordModelRetry(String outcome) {
        try {
            if (this.metrics != null) {
                this.metrics.recordModelRetry(outcome);
            }
        } catch (Exception ignored) {
            // metrics must never affect the agent loop
        }
    }

    private Flux<ChatClientResponse> streamWithToolCallResponses(
            Flux<ChatClientResponse> responseFlux,
            ChatClientRequest finalRequest,
            StreamAdvisorChain streamAdvisorChain,
            ChatClientRequest originalRequest,
            ToolCallingChatOptions optionsCopy) {

        AtomicReference<ChatClientResponse> aggregatedResponseRef = new AtomicReference<>();
        return CHAT_CLIENT_MESSAGE_AGGREGATOR
                .aggregateChatClientResponse(responseFlux, aggregatedResponseRef::set)
                .concatWith(Flux.defer(() -> this.handleToolCallRecursion(aggregatedResponseRef.get(),
                        finalRequest, streamAdvisorChain, originalRequest, optionsCopy)))
                .filter(ccr -> !this.eligibilityChecker.isToolCallResponse(ccr.chatResponse()));
    }

    private Flux<ChatClientResponse> handleToolCallRecursion(ChatClientResponse aggregatedResponse,
                                                             ChatClientRequest finalRequest,
                                                             StreamAdvisorChain streamAdvisorChain,
                                                             ChatClientRequest originalRequest,
                                                             ToolCallingChatOptions optionsCopy) {
        if (aggregatedResponse == null) {
            return Flux.empty();
        }
        aggregatedResponse = this.doAfterStream(aggregatedResponse, streamAdvisorChain);
        ChatResponse chatResponse = aggregatedResponse.chatResponse();
        this.recordRound(chatResponse);

        boolean isToolCall = this.eligibilityChecker.isToolCallResponse(chatResponse);
        this.guard.afterModelResponse(isToolCall);
        if (this.guard.isLimitReached() || !isToolCall) {
            return this.doFinalizeLoopStream(Flux.empty(), streamAdvisorChain);
        }

        final ChatClientResponse finalAggregatedResponse = aggregatedResponse;
        Flux<ChatClientResponse> toolCallFlux = Flux.deferContextual(ctx -> {
            ToolExecutionResult toolExecutionResult;
            try {
                ToolCallReactiveContextHolder.setContext(ctx);
                toolExecutionResult = this.toolCallingManager.executeToolCalls(
                        finalRequest.prompt(), finalAggregatedResponse.chatResponse());
            } finally {
                ToolCallReactiveContextHolder.clearContext();
            }
            if (this.guard.isLimitReached()) {
                return this.doFinalizeLoopStream(Flux.empty(), streamAdvisorChain);
            }
            if (toolExecutionResult.returnDirect()) {
                return Flux.just(finalAggregatedResponse.mutate()
                        .chatResponse(ChatResponse.builder()
                                .from(finalAggregatedResponse.chatResponse())
                                .generations(ToolExecutionResult.buildGenerations(toolExecutionResult))
                                .build())
                        .build());
            }
            List<Message> nextInstructions = this.doGetNextInstructionsForToolCallStream(
                    finalRequest, finalAggregatedResponse, toolExecutionResult);
            return this.internalStream(streamAdvisorChain, originalRequest, optionsCopy, nextInstructions);
        });
        return toolCallFlux.subscribeOn(Schedulers.boundedElastic());
    }

    // -------------------------------------------------------------------------
    // Hooks (context collectors / legacy metrics)
    // -------------------------------------------------------------------------

    @Override
    protected @NonNull ChatClientRequest doInitializeLoop(ChatClientRequest chatClientRequest,
                                                          @NonNull CallAdvisorChain callAdvisorChain) {
        chatClientRequest.context().putIfAbsent(CONTEXT_TOOL_CALL_RECORDS,
                new ArrayList<AgentLoopResult.ToolCallRecord>());
        chatClientRequest.context().putIfAbsent(CONTEXT_TURNS, new int[] { 0 });
        return super.doInitializeLoop(chatClientRequest, callAdvisorChain);
    }

    @Override
    protected @NonNull ChatClientRequest doBeforeCall(ChatClientRequest chatClientRequest,
                                                      @NonNull CallAdvisorChain callAdvisorChain) {
        int[] counter = (int[]) chatClientRequest.context().get(CONTEXT_TURNS);
        if (counter != null) {
            counter[0]++;
        }
        return super.doBeforeCall(chatClientRequest, callAdvisorChain);
    }

    @Override
    protected @NonNull ChatClientResponse doAfterCall(@NonNull ChatClientResponse chatClientResponse,
                                                      @NonNull CallAdvisorChain callAdvisorChain) {
        ChatClientResponse response = super.doAfterCall(chatClientResponse, callAdvisorChain);
        ChatResponse cr = response.chatResponse();
        if (cr != null && cr.hasToolCalls()) {
            recordToolCalls(cr, response.context());
        }
        response.context().putIfAbsent(CONTEXT_TOOL_CALL_RECORDS,
                chatClientResponse.context().get(CONTEXT_TOOL_CALL_RECORDS));
        response.context().putIfAbsent(CONTEXT_TURNS,
                chatClientResponse.context().get(CONTEXT_TURNS));
        return response;
    }

    @Override
    protected @NonNull ChatClientResponse doFinalizeLoop(@NonNull ChatClientResponse chatClientResponse,
                                                         @NonNull CallAdvisorChain callAdvisorChain) {
        ChatClientResponse response = super.doFinalizeLoop(chatClientResponse, callAdvisorChain);
        if (response != null) {
            response.context().putIfAbsent(CONTEXT_TOOL_CALL_RECORDS,
                    chatClientResponse.context().get(CONTEXT_TOOL_CALL_RECORDS));
            response.context().putIfAbsent(CONTEXT_TURNS,
                    chatClientResponse.context().get(CONTEXT_TURNS));
        }
        return response;
    }

    @Override
    protected @NonNull ChatClientRequest doInitializeLoopStream(ChatClientRequest chatClientRequest,
                                                                @NonNull StreamAdvisorChain streamAdvisorChain) {
        chatClientRequest.context().putIfAbsent(CONTEXT_TOOL_CALL_RECORDS,
                new ArrayList<AgentLoopResult.ToolCallRecord>());
        chatClientRequest.context().putIfAbsent(CONTEXT_TURNS, new int[] { 0 });
        return super.doInitializeLoopStream(chatClientRequest, streamAdvisorChain);
    }

    @Override
    protected @NonNull ChatClientRequest doBeforeStream(ChatClientRequest chatClientRequest,
                                                        @NonNull StreamAdvisorChain streamAdvisorChain) {
        int[] counter = (int[]) chatClientRequest.context().get(CONTEXT_TURNS);
        if (counter != null) {
            counter[0]++;
        }
        return super.doBeforeStream(chatClientRequest, streamAdvisorChain);
    }

    @Override
    protected @NonNull ChatClientResponse doAfterStream(ChatClientResponse chatClientResponse,
                                                        @NonNull StreamAdvisorChain streamAdvisorChain) {
        ChatClientResponse response = super.doAfterStream(chatClientResponse, streamAdvisorChain);
        ChatResponse cr = response.chatResponse();
        if (cr != null && cr.hasToolCalls()) {
            recordToolCalls(cr, response.context());
        }
        response.context().putIfAbsent(CONTEXT_TOOL_CALL_RECORDS,
                chatClientResponse.context().get(CONTEXT_TOOL_CALL_RECORDS));
        response.context().putIfAbsent(CONTEXT_TURNS,
                chatClientResponse.context().get(CONTEXT_TURNS));
        return response;
    }

    @Override
    protected @NonNull Flux<ChatClientResponse> doFinalizeLoopStream(
            @NonNull Flux<ChatClientResponse> chatClientResponseFlux,
            @NonNull StreamAdvisorChain streamAdvisorChain) {
        return super.doFinalizeLoopStream(chatClientResponseFlux, streamAdvisorChain);
    }

    @SuppressWarnings("unchecked")
    private void recordToolCalls(ChatResponse chatResponse,
                                 java.util.Map<String, Object> context) {
        List<AgentLoopResult.ToolCallRecord> records =
                (List<AgentLoopResult.ToolCallRecord>) context.get(CONTEXT_TOOL_CALL_RECORDS);
        if (records == null) {
            return;
        }
        for (Generation gen : chatResponse.getResults()) {
            if (gen.getOutput() != null && gen.getOutput().hasToolCalls()) {
                for (var tc : gen.getOutput().getToolCalls()) {
                    records.add(new AgentLoopResult.ToolCallRecord(
                            tc.name(), tc.arguments(),
                            null, // result filled later from final response
                            false, 0));
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private static String extractText(ChatResponse chatResponse) {
        if (chatResponse == null || chatResponse.getResult() == null
                || chatResponse.getResult().getOutput() == null
                || chatResponse.getResult().getOutput().getText() == null) {
            return "";
        }
        return chatResponse.getResult().getOutput().getText();
    }

    /** Local view of Spring AI usage metadata without depending on engine extractUsage. */
    private record TokenUsageView(long inputTokens, long outputTokens) {
        static TokenUsageView of(ChatResponse resp) {
            if (resp == null || resp.getMetadata() == null || resp.getMetadata().getUsage() == null) {
                return new TokenUsageView(0L, 0L);
            }
            var usage = resp.getMetadata().getUsage();
            return new TokenUsageView(
                    usage.getPromptTokens(),
                    usage.getCompletionTokens() != null ? usage.getCompletionTokens() : 0L);
        }
    }
}
