package com.incidentlab.agent.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.incidentlab.agent.agent.RunLog;
import com.incidentlab.agent.eval.Grader.Grade;
import com.incidentlab.agent.eval.Scenario.Case;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class GraderTest {

    private static final Path SCENARIOS = Path.of("..", "scenarios");
    private static final Path CASES = Path.of("..", "evaluation", "cases.yaml");

    private static final String RIGHT = cause(1, "notification-service", "external email provider", "Sending one email became slow.");
    private static final String WRONG = cause(1, "order-service", "PricingService", "NullPointerException for some promo codes.");

    private static String cause(int rank, String service, String component, String cause) {
        return "{\"rank\":%d,\"service\":\"%s\",\"component\":\"%s\",\"cause\":\"%s\",\"evidence\":[\"email was slow\"]}"
                .formatted(rank, service, component, cause);
    }

    private static JsonNode diagnosis(String... causes) {
        return JsonMapper.shared().readTree("{\"summary\":\"The email provider is slow\",\"root_causes\":[" + String.join(",", causes) + "]}");
    }

    private static Scenario f03() throws Exception {
        return Scenario.load(SCENARIOS).get("F03");
    }

    @Test
    void everyScenarioFileAndCaseIsGradable() throws Exception {
        Map<String, Scenario> scenarios = Scenario.load(SCENARIOS);
        assertThat(scenarios).containsKeys("F01", "F02", "F03", "F04", "F05");
        assertThat(scenarios.values()).allSatisfy(s -> assertThat(s.mentions()).isNotEmpty());
        List<Case> cases = Scenario.loadCases(CASES, scenarios);
        assertThat(cases).extracting(Case::id).doesNotHaveDuplicates().contains("F01", "MIX-F04");
        assertThat(Evaluator.select(cases, "F02, F01")).extracting(Case::id).containsExactly("F02", "F01");
        assertThatThrownBy(() -> Evaluator.select(cases, "F99")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void needsTheServiceAndTheMechanism() throws Exception {
        assertThat(Grader.grade(diagnosis(RIGHT), f03())).isEqualTo(new Grade(1, 1, ""));

        Grade vague = Grader.grade(diagnosis(cause(1, "notification-service", "Kafka consumer", "The consumer can't keep up.")), f03());
        assertThat(vague.top3()).isFalse();
        assertThat(vague.top1Service()).isTrue();
        assertThat(vague.why()).contains("email");

        Grade blamesCaller = Grader.grade(diagnosis(cause(1, "order-service", "email provider", "slow")), f03());
        assertThat(blamesCaller.top3()).isFalse();
        assertThat(blamesCaller.why()).contains("service is order-service");
    }

    @Test
    void usesTheStatedRankNotTheOrderInTheList() throws Exception {
        Grade grade = Grader.grade(diagnosis(RIGHT.replace("\"rank\":1", "\"rank\":2"), WRONG), f03());
        assertThat(grade.top1()).isFalse();
        assertThat(grade.top3()).isTrue();
        assertThat(grade.causeRank()).isEqualTo(2);
    }

    @Test
    void missingDiagnosisIsWrong() throws Exception {
        assertThat(Grader.grade(null, f03()).top3()).isFalse();
        assertThat(Grader.grade(diagnosis(), f03()).why()).isEqualTo("no diagnosis");
    }

    @Test
    void reportCountsFailuresAsWrongAndIgnoresOtherWindows() throws Exception {
        Case c = Scenario.loadCases(CASES, Scenario.load(SCENARIOS)).stream().filter(x -> x.id().equals("F03")).findFirst().orElseThrow();
        String md = Report.markdown(List.of(c), List.of(
                run(c, c.window().start(), diagnosis(RIGHT), null),
                run(c, c.window().start(), null, "turn limit reached"),
                run(c, c.window().start().minusSeconds(60), diagnosis(RIGHT), null)));

        assertThat(md).contains("| Runs | 2 |")
                .contains("| **Correct cause ranked first** | 1/2 (50%) |")
                .contains("Agent (model-x, medium)")
                .contains("turn limit reached");
    }

    private static RunLog run(Case c, Instant start, JsonNode diagnosis, String error) {
        return new RunLog("x", c.scenario().symptom(), start, c.window().end(), "anthropic", "model-x", "medium", Instant.EPOCH,
                1000, error == null ? RunLog.Status.DIAGNOSED : RunLog.Status.NO_DIAGNOSIS, error, diagnosis,
                new RunLog.Usage(1, 1, 0, 0, 0, 0, 0.05), List.of());
    }
}
