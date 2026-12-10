package com.incidentlab.agent.config;

import java.nio.file.Path;
import org.springframework.boot.context.properties.ConfigurationProperties;

/** Settings for the diagnosis loop ({@code agent.*} in application.yml). */
@ConfigurationProperties("agent")
public record AgentProperties(
        String model,
        String effort,
        int maxTokens,
        int maxTurns,
        int ollamaContextTokens,
        Path runsDir) {
}
