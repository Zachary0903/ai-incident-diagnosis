package com.incidentlab.agent.agent;

import com.incidentlab.agent.config.AgentProperties;
import com.incidentlab.agent.observability.TimeWindow;
import com.incidentlab.agent.tools.ToolRegistry;
import com.incidentlab.agent.tools.ToolRegistry.ToolOutcome;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * The diagnosis loop on Spring AI's {@link ChatModel}: send the conversation, run the requested
 * tools, append their results, repeat until the model submits a valid diagnosis.
 *
 * <p>Neither Spring AI chat model used here executes tools on its own, so this loop dispatches
 * every call itself. That keeps each turn visible for the run log and lets the run end exactly
 * on {@code submit_diagnosis}. History is append-only: each {@link AssistantMessage} goes back
 * exactly as returned (including reasoning parts), which keeps Claude's prompt cache and its
 * thinking blocks valid across turns.
 */
@Component
public class DiagnosisAgent {

    static final int MAX_NUDGES = 2;
    static final String NUDGE = "Finish by calling submit_diagnosis with your ranked root causes and the evidence for each.";

    private final ChatModel chatModel;
    private final ModelProvider provider;
    private final AgentProperties props;
    private final ToolRegistry registry;
    private final String systemPrompt;

    @Autowired
    public DiagnosisAgent(ChatModel chatModel, AgentProperties props, ToolRegistry registry) {
        this(chatModel, ModelProvider.of(chatModel, props), props, registry);
    }

    DiagnosisAgent(ChatModel chatModel, ModelProvider provider, AgentProperties props, ToolRegistry registry) {
        this.chatModel = chatModel;
        this.provider = provider;
        this.props = props;
        this.registry = registry;
        try {
            this.systemPrompt = new ClassPathResource("prompts/system-prompt.md").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public ModelProvider provider() {
        return provider;
    }

    public RunLog diagnose(String label, String symptom, TimeWindow window, Consumer<String> progress) {
        Instant startedAt = Instant.now();
        List<Message> messages = new ArrayList<>();
        messages.add(new SystemMessage(systemPrompt));
        messages.add(new UserMessage(userPrompt(symptom, window)));
        List<RunLog.Turn> turns = new ArrayList<>();
        long[] tokens = new long[4];          // input (uncached), output, cache write, cache read
        int toolCalls = 0;
        int nudges = 0;
        RunLog.Status status = RunLog.Status.NO_DIAGNOSIS;
        String error = null;
        JsonNode diagnosis = null;
        String model = props.model();

        try {
            ChatOptions options = provider.options(registry.callbacks());
            for (int turn = 1; turn <= props.maxTurns(); turn++) {
                long t0 = System.nanoTime();
                ChatResponse response = chatModel.call(new Prompt(List.copyOf(messages), options));
                long latencyMs = (System.nanoTime() - t0) / 1_000_000;
                if (response.getResults().size() != 1) {
                    throw new IllegalStateException("expected one generation per response, got " + response.getResults().size());
                }
                Generation generation = response.getResult();
                AssistantMessage reply = generation.getOutput();
                messages.add(reply);
                if (response.getMetadata().getModel() != null && !response.getMetadata().getModel().isBlank()) {
                    model = response.getMetadata().getModel();
                }

                long[] t = tokenCounts(response.getMetadata().getUsage());
                for (int i = 0; i < 4; i++) {
                    tokens[i] += t[i];
                }
                List<String> thinking = reply.getReasoning().stream()
                        .map(r -> firstNonBlank(r.summary(), r.text()))
                        .filter(s -> !s.isBlank())
                        .toList();
                String text = reply.getText() == null ? "" : reply.getText().strip();
                String finish = generation.getMetadata().getFinishReason();
                progress.accept(String.format("turn %d: %.1fs, %s, tokens in %d / out %d / cache write %d / cache read %d",
                        turn, latencyMs / 1000.0, finish, t[0], t[1], t[2], t[3]));
                thinking.forEach(s -> progress.accept("  thinking: " + oneLine(s, 400)));
                if (!text.isEmpty()) {
                    progress.accept("  says: " + oneLine(text, 400));
                }

                List<RunLog.ToolCall> callLogs = new ArrayList<>();
                String reason = finish == null ? "" : finish.toLowerCase(Locale.ROOT);
                if (reason.contains("refusal") || reason.contains("content_filter")) {
                    turns.add(turnLog(turn, model, finish, latencyMs, t, thinking, text, callLogs));
                    status = RunLog.Status.REFUSED;
                    error = "the model declined the request (" + finish + ")";
                    break;
                }
                if (!reply.hasToolCalls() && (reason.contains("max_tokens") || reason.equals("length"))) {
                    turns.add(turnLog(turn, model, finish, latencyMs, t, thinking, text, callLogs));
                    status = RunLog.Status.FAILED;
                    error = "response cut off (" + finish + "); raise agent.max-tokens";
                    break;
                }
                if (!reply.hasToolCalls()) {
                    turns.add(turnLog(turn, model, finish, latencyMs, t, thinking, text, callLogs));
                    if (nudges < MAX_NUDGES) {
                        nudges++;
                        messages.add(new UserMessage(NUDGE));
                        progress.accept("  (stopped without submitting; asking for " + ToolRegistry.SUBMIT + ")");
                        continue;
                    }
                    error = "the model stopped without calling " + ToolRegistry.SUBMIT;
                    break;
                }

                List<ToolResultPart> results = new ArrayList<>();
                JsonNode submitted = null;
                for (AssistantMessage.ToolCall call : reply.getToolCalls()) {
                    long c0 = System.nanoTime();
                    JsonNode input;
                    ToolOutcome outcome;
                    try {
                        input = ToolRegistry.parseArguments(call.arguments());
                        outcome = registry.execute(call.name(), input, window);
                    } catch (JacksonException e) {
                        input = null;
                        outcome = new ToolOutcome("Error: the arguments are not valid JSON: " + e.getOriginalMessage(), true);
                    }
                    long callMs = (System.nanoTime() - c0) / 1_000_000;
                    if (ToolRegistry.SUBMIT.equals(call.name()) && !outcome.error()) {
                        submitted = input;
                    } else if (!ToolRegistry.SUBMIT.equals(call.name())) {
                        toolCalls++;
                    }
                    progress.accept(String.format("  %s %s -> %s%,d chars in %d ms", call.name(),
                            oneLine(String.valueOf(call.arguments()), 160), outcome.error() ? "ERROR, " : "",
                            outcome.content().length(), callMs));
                    callLogs.add(new RunLog.ToolCall(call.id(), call.name(), input, outcome.error(), callMs, outcome.content()));
                    results.add(toolResult(call, outcome));
                }
                turns.add(turnLog(turn, model, finish, latencyMs, t, thinking, text, callLogs));
                if (submitted != null) {
                    diagnosis = submitted;
                    status = RunLog.Status.DIAGNOSED;
                    break;
                }
                // every result of this turn goes back in one message
                messages.add(ToolResponseMessage.builder().results(results).build());
            }
            if (status == RunLog.Status.NO_DIAGNOSIS && error == null) {
                error = "turn limit reached (agent.max-turns=" + props.maxTurns() + ")";
            }
        } catch (RuntimeException e) {
            status = RunLog.Status.FAILED;
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }

        double cost = provider.estimateCostUsd(tokens[0], tokens[1], tokens[2], tokens[3]);
        return new RunLog(label, symptom, window.start(), window.end(), provider.name(), model, props.effort(), startedAt,
                Duration.between(startedAt, Instant.now()).toMillis(), status, error, diagnosis,
                new RunLog.Usage(turns.size(), toolCalls, tokens[0], tokens[1], tokens[2], tokens[3], cost),
                turns);
    }

    static String userPrompt(String symptom, TimeWindow window) {
        return "Page received: \"" + symptom + "\"\n\n"
                + "Incident window: " + window.start() + " to " + window.end() + " (UTC). The tools default to this "
                + "window; pass start/end to look before it (baseline, preceding changes) or after it.\n\n"
                + "Find the root cause.";
    }

    /**
     * Token counts {input (uncached), output, cache write, cache read}. Prefers the provider's
     * native usage when it is Anthropic's, whose input count already excludes cached tokens;
     * otherwise uses Spring AI's portable counts.
     */
    static long[] tokenCounts(Usage usage) {
        if (usage == null) {
            return new long[4];
        }
        if (usage.getNativeUsage() instanceof com.anthropic.models.messages.Usage u) {
            return new long[] {u.inputTokens(), u.outputTokens(),
                    u.cacheCreationInputTokens().orElse(0L), u.cacheReadInputTokens().orElse(0L)};
        }
        long write = usage.getCacheWriteInputTokens() == null ? 0 : usage.getCacheWriteInputTokens();
        long read = usage.getCacheReadInputTokens() == null ? 0 : usage.getCacheReadInputTokens();
        long prompt = usage.getPromptTokens() == null ? 0 : usage.getPromptTokens();
        long completion = usage.getCompletionTokens() == null ? 0 : usage.getCompletionTokens();
        return new long[] {Math.max(0, prompt - write - read), completion, write, read};
    }

    private static ToolResultPart toolResult(AssistantMessage.ToolCall call, ToolOutcome outcome) {
        return new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(outcome.content())), outcome.error(), null, Map.of());
    }

    private static RunLog.Turn turnLog(int turn, String model, String finish, long latencyMs, long[] t,
                                       List<String> thinking, String text, List<RunLog.ToolCall> calls) {
        return new RunLog.Turn(turn, model, finish, latencyMs, t[0], t[1], t[2], t[3], thinking, text, calls);
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) {
            return a.strip();
        }
        return b == null ? "" : b.strip();
    }

    private static String oneLine(String s, int max) {
        String t = s.replaceAll("\\s+", " ").strip();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }
}
