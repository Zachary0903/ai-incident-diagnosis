package com.incidentlab.agent.agent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.incidentlab.agent.config.AgentProperties;
import com.incidentlab.agent.observability.TimeWindow;
import com.incidentlab.agent.tools.ToolRegistry;
import com.incidentlab.agent.tools.ToolRegistryTestSupport;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.anthropic.AnthropicCacheStrategy;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.ollama.api.OllamaChatOptions;

class DiagnosisAgentTest {

    static final TimeWindow WINDOW = new TimeWindow(Instant.parse("2026-11-24T00:10:00Z"), Instant.parse("2026-11-24T00:20:00Z"));
    static final AgentProperties PROPS = new AgentProperties("claude-sonnet-5-5", "medium", 16000, 30, 32768, Path.of("runs"));
    static final String VALID_DIAGNOSIS = """
            {"summary":"Orders fail with 503 since 00:10 because the warehouse call inside inventory reservations takes 3.5 s.",
             "root_causes":[{"rank":1,"service":"inventory-service","component":"warehouse API call in POST /inventory/reserve",
               "category":"downstream-latency","cause":"Reservations wait 3.5 s on the warehouse; order-service gives up after 2 s.",
               "confidence":"high","evidence":["POST /orders 5xx 100% from 00:11","reserve span self=3501ms"]}],
             "recommended_actions":["Fail fast on the warehouse call"]}""";

    private final ToolRegistry registry = new ToolRegistry(ToolRegistryTestSupport.allTools());

    /** A ChatModel that replays scripted replies and records every prompt it receives. */
    static final class ScriptedModel implements ChatModel {
        final Deque<ChatResponse> replies = new ArrayDeque<>();
        final List<Prompt> prompts = new ArrayList<>();
        final List<AssistantMessage> returned = new ArrayList<>();

        ScriptedModel reply(AssistantMessage message, String finishReason) {
            replies.add(new ChatResponse(List.of(new Generation(message,
                    ChatGenerationMetadata.builder().finishReason(finishReason).build()))));
            return this;
        }

        ScriptedModel callTools(String... nameAndArgs) {
            List<AssistantMessage.ToolCall> calls = new ArrayList<>();
            for (int i = 0; i < nameAndArgs.length; i += 2) {
                calls.add(new AssistantMessage.ToolCall("call-" + (replies.size() + 1) + "-" + i, "function", nameAndArgs[i], nameAndArgs[i + 1]));
            }
            return reply(AssistantMessage.builder().content("").toolCalls(calls).build(), "tool_use");
        }

        @Override
        public ChatResponse call(Prompt prompt) {
            prompts.add(prompt);
            ChatResponse response = replies.removeFirst();
            returned.add(response.getResult().getOutput());
            return response;
        }
    }

    private DiagnosisAgent agent(ScriptedModel model) {
        return new DiagnosisAgent(model, new ModelProvider.Claude(PROPS), PROPS, registry);
    }

    @Test
    void runsToolsThenEndsOnValidSubmission() {
        ScriptedModel model = new ScriptedModel()
                .callTools("list_recent_changes", "{}", "get_trace", "{}")      // two calls in one turn
                .callTools(ToolRegistry.SUBMIT, VALID_DIAGNOSIS);

        RunLog run = agent(model).diagnose("F05", "orders failing", WINDOW, s -> { });

        assertThat(run.status()).isEqualTo(RunLog.Status.DIAGNOSED);
        assertThat(run.diagnosis().path("root_causes").get(0).path("service").asString()).isEqualTo("inventory-service");
        assertThat(run.usage().requests()).isEqualTo(2);
        assertThat(run.usage().toolCalls()).isEqualTo(2);
        assertThat(run.provider()).isEqualTo("anthropic");

        // turn 2 saw: system, page, Claude's reply as returned, then both results in ONE tool message
        List<Message> second = model.prompts.get(1).getInstructions();
        assertThat(second).hasSize(4);
        assertThat(second.get(0)).isInstanceOf(SystemMessage.class);
        assertThat(second.get(1)).isInstanceOf(UserMessage.class);
        assertThat(second.get(2)).isSameAs(model.returned.get(0));         // replayed exactly as returned
        ToolResponseMessage results = (ToolResponseMessage) second.get(3);
        assertThat(results.getResults()).hasSize(2);
        assertThat(results.getResults().get(0).isError()).isFalse();
        assertThat(results.getResults().get(1).isError()).isTrue();          // get_trace without trace_id
        assertThat(run.turns().get(0).toolCalls().get(1).result()).isEqualTo("Error: 'trace_id' is required");
    }

    @Test
    void invalidSubmissionIsSentBackForCorrection() {
        ScriptedModel model = new ScriptedModel()
                .callTools(ToolRegistry.SUBMIT, "{\"summary\":\"x\",\"root_causes\":[],\"recommended_actions\":[]}")
                .callTools(ToolRegistry.SUBMIT, VALID_DIAGNOSIS);

        RunLog run = agent(model).diagnose("F05", "orders failing", WINDOW, s -> { });

        assertThat(run.status()).isEqualTo(RunLog.Status.DIAGNOSED);
        assertThat(run.turns().get(0).toolCalls().get(0).error()).isTrue();
        assertThat(run.turns().get(0).toolCalls().get(0).result()).contains("root_causes");
    }

    @Test
    void nudgesTwiceWhenTheModelStopsWithoutSubmitting() {
        ScriptedModel model = new ScriptedModel();
        for (int i = 0; i < 3; i++) {
            model.reply(new AssistantMessage("I think it is the database."), "end_turn");
        }

        RunLog run = agent(model).diagnose("F01", "slow orders", WINDOW, s -> { });

        assertThat(run.status()).isEqualTo(RunLog.Status.NO_DIAGNOSIS);
        assertThat(run.usage().requests()).isEqualTo(3);
        assertThat(model.prompts.get(2).getInstructions().get(model.prompts.get(2).getInstructions().size() - 1).getText())
                .isEqualTo(DiagnosisAgent.NUDGE);
    }

    @Test
    void refusalEndsTheRun() {
        ScriptedModel model = new ScriptedModel().reply(new AssistantMessage(""), "refusal");
        RunLog run = agent(model).diagnose("F02", "errors", WINDOW, s -> { });
        assertThat(run.status()).isEqualTo(RunLog.Status.REFUSED);
    }

    @Test
    void malformedToolArgumentsBecomeAnErrorResult() {
        ScriptedModel model = new ScriptedModel()
                .callTools("search_logs", "{not json")
                .callTools(ToolRegistry.SUBMIT, VALID_DIAGNOSIS);

        RunLog run = agent(model).diagnose("F04", "errors", WINDOW, s -> { });

        assertThat(run.status()).isEqualTo(RunLog.Status.DIAGNOSED);
        assertThat(run.turns().get(0).toolCalls().get(0).result()).startsWith("Error: the arguments are not valid JSON");
    }

    @Test
    void claudeOptionsUseAdaptiveThinkingEffortAndConversationCaching() {
        AnthropicChatOptions options = (AnthropicChatOptions) new ModelProvider.Claude(PROPS).options(registry.callbacks());

        assertThat(options.getModel()).isEqualTo("claude-sonnet-5-5");
        assertThat(options.getMaxTokens()).isEqualTo(16000);
        assertThat(options.getThinking().isAdaptive()).isTrue();
        assertThat(options.getThinking().asAdaptive().display()).contains(ThinkingConfigAdaptive.Display.SUMMARIZED);
        assertThat(options.getOutputConfig().effort().orElseThrow().asString()).isEqualTo("medium");
        assertThat(options.getCacheOptions().getStrategy()).isEqualTo(AnthropicCacheStrategy.CONVERSATION_HISTORY);
        assertThat(options.getToolCallbacks()).hasSize(ToolRegistryTestSupport.toolCount() + 1);
        assertThat(options.getToolChoice()).isNull();            // auto: forced tool use is rejected by current Claude models
    }

    @Test
    void ollamaOptionsNeedAPulledModel() {
        AgentProperties local = new AgentProperties("qwen-test:8b", "medium", 8000, 30, 32768, Path.of("runs"));
        OllamaChatOptions options = (OllamaChatOptions) new ModelProvider.Ollama(local).options(registry.callbacks());
        assertThat(options.getModel()).isEqualTo("qwen-test:8b");
        assertThat(options.getNumCtx()).isEqualTo(32768);
        assertThat(options.getToolCallbacks()).hasSize(ToolRegistryTestSupport.toolCount() + 1);

        assertThatThrownBy(() -> new ModelProvider.Ollama(PROPS).options(registry.callbacks()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("ollama list");
        assertThat(new ModelProvider.Ollama(local).estimateCostUsd(1000, 1000, 0, 0)).isZero();
    }

    @Test
    void portableUsageSplitsCachedFromUncachedInput() {
        Usage usage = new Usage() {
            public Integer getPromptTokens() { return 12_000; }
            public Integer getCompletionTokens() { return 800; }
            public Object getNativeUsage() { return null; }
            public Long getCacheReadInputTokens() { return 9_000L; }
            public Long getCacheWriteInputTokens() { return 2_000L; }
        };
        assertThat(DiagnosisAgent.tokenCounts(usage)).containsExactly(1_000, 800, 2_000, 9_000);
        assertThat(DiagnosisAgent.tokenCounts(null)).containsExactly(0, 0, 0, 0);
    }

    @Test
    void userPromptStatesSymptomAndWindow() {
        assertThat(DiagnosisAgent.userPrompt("orders failing", WINDOW))
                .contains("\"orders failing\"").contains("2026-11-24T00:10:00Z to 2026-11-24T00:20:00Z");
    }

    @Test
    void costEstimateUsesListPrices() {
        assertThat(Pricing.estimateUsd("claude-sonnet-5-5", 10_000, 2_000, 5_000, 100_000))
                .isCloseTo(0.0020 * 10 + 0.010 * 2 + 0.0025 * 5 + 0.0001 * 100, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(Pricing.estimateUsd("unknown-model", 1, 1, 1, 1)).isNaN();
    }
}
