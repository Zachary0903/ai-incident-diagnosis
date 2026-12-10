package com.incidentlab.agent;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class DiagnosisAgentApplicationTest {

    @Test
    void providerShortcutBecomesTheSpringAiProperty() {
        assertThat(DiagnosisAgentApplication.withProvider(new String[] {"--provider", "ollama", "--tools-only"}))
                .containsExactly("--spring.ai.model.chat=ollama", "--tools-only");
        assertThat(DiagnosisAgentApplication.withProvider(new String[] {"--provider=anthropic", "--symptom", "x"}))
                .containsExactly("--spring.ai.model.chat=anthropic", "--symptom", "x");
    }
}
