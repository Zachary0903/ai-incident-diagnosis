package com.incidentlab.agent.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.incidentlab.agent.observability.TimeWindow;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DiagnoseCommandTest {

    @Test
    void parsesBothOptionStylesAndSkipsSpringProperties() {
        Map<String, String> args = DiagnoseCommand.parse(new String[] {
                "--symptom", "orders failing with 503", "--since=20m", "--tools-only", "--agent.model=claude-opus-5-5"});

        assertThat(args).containsEntry("symptom", "orders failing with 503")
                .containsEntry("since", "20m")
                .containsEntry("tools-only", "")
                .doesNotContainKey("agent.model");
    }

    @Test
    void windowFromStartEndOrSince() {
        TimeWindow fixed = DiagnoseCommand.window(Map.of("start", "2026-11-24T00:10:00Z", "end", "2026-11-24T00:20:00Z"));
        assertThat(fixed.start()).isEqualTo(Instant.parse("2026-11-24T00:10:00Z"));

        TimeWindow recent = DiagnoseCommand.window(Map.of("since", "20m"));
        assertThat(recent.length()).isEqualTo(Duration.ofMinutes(20));

        assertThatThrownBy(() -> DiagnoseCommand.window(Map.of("start", "2026-11-24T00:10:00Z")))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
