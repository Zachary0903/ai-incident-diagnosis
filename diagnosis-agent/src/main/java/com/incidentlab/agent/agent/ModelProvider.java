package com.incidentlab.agent.agent;

import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.ThinkingConfigAdaptive;
import com.incidentlab.agent.config.AgentProperties;
import java.util.List;
import org.springframework.ai.anthropic.AnthropicCacheOptions;
import org.springframework.ai.anthropic.AnthropicCacheStrategy;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.ollama.OllamaChatModel;
import org.springframework.ai.ollama.api.OllamaChatOptions;
import org.springframework.ai.tool.ToolCallback;

/**
 * The provider-specific part of a request. The loop itself only uses Spring AI's {@link ChatModel};
 * this builds the {@link ChatOptions} that carry each provider's own settings.
 */
public sealed interface ModelProvider {

    /** Short provider name for logs and run files, e.g. {@code anthropic}. */
    String name();

    /** Options for every request of one diagnosis; identical across turns so prompt caching holds. */
    ChatOptions options(List<ToolCallback> tools);

    /** Rough cost in USD of a run's tokens; NaN when unknown, 0 for local models. */
    double estimateCostUsd(long input, long output, long cacheWrite, long cacheRead);

    static ModelProvider of(ChatModel chatModel, AgentProperties props) {
        if (chatModel instanceof AnthropicChatModel) {
            return new Claude(props);
        }
        if (chatModel instanceof OllamaChatModel) {
            return new Ollama(props);
        }
        throw new IllegalStateException("Unsupported ChatModel " + chatModel.getClass().getName()
                + "; set spring.ai.model.chat to anthropic or ollama");
    }

    /**
     * Claude through Spring AI's Anthropic module (which wraps the official Anthropic Java SDK).
     * Adaptive thinking with summarized display, so run logs show the reasoning; explicit effort;
     * Spring AI's conversation-history cache strategy places cache breakpoints on the system
     * prompt, tools and the growing history. {@code tool_choice} stays auto: current Claude
     * models reject forced tool use, so the loop asks the model to submit instead.
     */
    record Claude(AgentProperties props) implements ModelProvider {

        @Override
        public String name() {
            return "anthropic";
        }

        @Override
        public ChatOptions options(List<ToolCallback> tools) {
            return AnthropicChatOptions.builder()
                    .model(props.model())
                    .maxTokens(props.maxTokens())
                    .thinkingAdaptive(ThinkingConfigAdaptive.Display.SUMMARIZED)
                    .effort(OutputConfig.Effort.of(props.effort()))
                    .cacheOptions(AnthropicCacheOptions.builder().strategy(AnthropicCacheStrategy.CONVERSATION_HISTORY).build())
                    .toolCallbacks(tools)
                    .build();
        }

        @Override
        public double estimateCostUsd(long input, long output, long cacheWrite, long cacheRead) {
            return Pricing.estimateUsd(props.model(), input, output, cacheWrite, cacheRead);
        }
    }

    /** A local model served by Ollama: no API cost, but a context window that must fit on the GPU. */
    record Ollama(AgentProperties props) implements ModelProvider {

        @Override
        public String name() {
            return "ollama";
        }

        @Override
        public ChatOptions options(List<ToolCallback> tools) {
            if (props.model() == null || props.model().startsWith("claude")) {
                throw new IllegalArgumentException("With the ollama provider, set --agent.model to a model you have "
                        + "pulled (see `ollama list`)");
            }
            return OllamaChatOptions.builder()
                    .model(props.model())
                    .numCtx(props.ollamaContextTokens())
                    .numPredict(props.maxTokens())
                    .toolCallbacks(tools)
                    .build();
        }

        @Override
        public double estimateCostUsd(long input, long output, long cacheWrite, long cacheRead) {
            return 0;
        }
    }
}
