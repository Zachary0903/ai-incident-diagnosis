package com.incidentlab.agent.eval;

import com.incidentlab.agent.agent.DiagnosisAgent;
import com.incidentlab.agent.agent.RunLog;
import com.incidentlab.agent.baseline.RuleBasedDiagnoser;
import com.incidentlab.agent.eval.Scenario.Case;
import com.incidentlab.agent.observability.PrometheusClient;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * Replays the recorded incidents in {@code evaluation/cases.yaml} and grades the answers.
 * <pre>
 *   --evaluate rules                     the rule-based baseline on every case (free)
 *   --evaluate agent [--repeat 3]        the agent on every case (each run costs money)
 *   --evaluate report                    only grade the run logs that are already there
 * </pre>
 * All three end with the report. Options: {@code --cases F01,F02}, {@code --runs <directory>}.
 * See {@code scripts/evaluate.sh}, which asks before it spends anything.
 */
@Component
public class Evaluator {

    static final Path SCENARIOS = Path.of("scenarios");
    static final Path CASES = Path.of("evaluation", "cases.yaml");
    static final Path REPORT = Path.of("evaluation", "results.md");
    static final Path DEFAULT_RUNS = Path.of("runs", "eval");

    private final RuleBasedDiagnoser rules;
    private final DiagnosisAgent agent;
    private final PrometheusClient prometheus;
    private final JsonMapper mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    private final PrintStream out = System.out;

    public Evaluator(RuleBasedDiagnoser rules, DiagnosisAgent agent, PrometheusClient prometheus) {
        this.rules = rules;
        this.agent = agent;
        this.prometheus = prometheus;
    }

    public int run(Map<String, String> args) throws IOException {
        String mode = args.get("evaluate");
        if (!List.of("rules", "agent", "report").contains(mode)) {
            throw new IllegalArgumentException("--evaluate takes rules, agent or report");
        }
        List<Case> cases = select(Scenario.loadCases(CASES, Scenario.load(SCENARIOS)), args.get("cases"));
        Path runs = args.containsKey("runs") ? Path.of(args.get("runs")) : DEFAULT_RUNS;
        boolean complete = true;
        if (!mode.equals("report")) {
            if (mode.equals("agent") && agent.provider().name().equals("anthropic")
                    && (System.getenv("ANTHROPIC_API_KEY") == null || System.getenv("ANTHROPIC_API_KEY").isBlank())) {
                throw new IllegalArgumentException("set ANTHROPIC_API_KEY to evaluate the agent with Claude");
            }
            requireTelemetry(cases);
            complete = replay(cases, mode.equals("agent"), Integer.parseInt(args.getOrDefault("repeat", "1")), runs);
        }

        String report = Report.markdown(cases, load(runs));
        out.println("\n" + report);
        // a partial or differently sourced table must not replace the published one
        if (!args.containsKey("cases") && !args.containsKey("runs")) {
            Files.writeString(REPORT, report);
            out.println("written to " + REPORT);
        }
        return complete ? 0 : 1;
    }

    static List<Case> select(List<Case> all, String ids) {
        if (ids == null || ids.isBlank()) {
            return all;
        }
        List<Case> selected = new ArrayList<>();
        for (String id : Arrays.stream(ids.split(",")).map(String::strip).toList()) {
            selected.add(all.stream().filter(c -> c.id().equals(id)).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("no case " + id + " in " + CASES)));
        }
        return selected;
    }

    /** Expired telemetry would look like a wrong diagnosis, so check before running anything. */
    private void requireTelemetry(List<Case> cases) {
        for (Case c : cases) {
            boolean recorded = prometheus.queryRange("sum(http_server_request_duration_seconds_count)", c.window(), Duration.ofMinutes(1))
                    .stream().anyMatch(s -> s.samples().size() >= c.window().length().toMinutes() - 1);
            if (!recorded) {
                throw new IllegalArgumentException("the metrics of case " + c.id() + " (" + c.window() + ") are gone or incomplete. "
                        + "The lab keeps metrics for 15 days and traces for 14; record the scenario again with scripts/run-scenario.sh");
            }
        }
    }

    private boolean replay(List<Case> cases, boolean useAgent, int repeat, Path runs) throws IOException {
        Files.createDirectories(runs);
        boolean complete = true;
        for (int i = 1; i <= repeat; i++) {
            for (Case c : cases) {
                String label = c.id() + (useAgent ? "-agent" : "-rules");
                RunLog run = useAgent
                        ? agent.diagnose(label, c.scenario().symptom(), c.window(), line -> { })
                        : rules.diagnose(label, c.scenario().symptom(), c.window());
                String stamp = run.startedAt().truncatedTo(ChronoUnit.MILLIS).toString().replace(":", "");
                mapper.writeValue(runs.resolve(stamp + "_" + label + ".json").toFile(), run);
                Grader.Grade grade = Grader.grade(run.diagnosis(), c.scenario());
                out.printf("%-8s run %d: %-7s %5.1f s  $%.3f  %s%n", c.id(), i, grade.top1() ? "correct" : "WRONG",
                        run.durationMs() / 1000.0, run.usage().estimatedCostUsd(),
                        run.error() != null ? run.error() : grade.why());
                complete &= run.status() != RunLog.Status.FAILED;
            }
        }
        return complete;
    }

    private List<RunLog> load(Path runs) throws IOException {
        if (!Files.isDirectory(runs)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(runs)) {
            return files.filter(f -> f.toString().endsWith(".json")).sorted()
                    .map(f -> mapper.readValue(f.toFile(), RunLog.class)).toList();
        }
    }
}
