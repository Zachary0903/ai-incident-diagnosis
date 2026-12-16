package com.incidentlab.agent.cli;

import com.incidentlab.agent.agent.DiagnosisAgent;
import com.incidentlab.agent.agent.RunLog;
import com.incidentlab.agent.config.AgentProperties;
import com.incidentlab.agent.eval.Evaluator;
import com.incidentlab.agent.observability.TimeWindow;
import com.incidentlab.agent.tools.ToolRegistry;
import com.incidentlab.agent.tools.ToolRegistry.ToolOutcome;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.ExitCodeGenerator;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Command line:
 * <pre>
 *   diagnose --symptom "orders failing with 503" [--since 15m | --start ISO --end ISO] [--label F05]
 *   diagnose --provider ollama --agent.model=&lt;pulled model&gt; --symptom "..."   # local model
 *   diagnose --tools-only [--since 15m | --start ISO --end ISO]        # run every tool, no model needed
 *   diagnose --tool search_logs --input '{"min_level":"error"}' [--start ISO --end ISO]
 *   diagnose --evaluate rules|agent|report                             # see eval.Evaluator
 * </pre>
 * Spring properties can be overridden too, e.g. {@code --agent.model=claude-opus-5-5 --agent.effort=high}.
 */
@Component
public class DiagnoseCommand implements ApplicationRunner, ExitCodeGenerator {

    private static final Pattern TRACE_ID = Pattern.compile("^- ([0-9a-f]{16,32}) ", Pattern.MULTILINE);
    private static final Pattern ERROR_SERVICE = Pattern.compile("^ {4}([a-z-]+) ERROR .*\\| exception ", Pattern.MULTILINE);

    private final DiagnosisAgent agent;
    private final ToolRegistry registry;
    private final AgentProperties props;
    private final Evaluator evaluator;
    private final ObjectMapper mapper;
    private final PrintStream out = System.out;
    private int exitCode;

    public DiagnoseCommand(DiagnosisAgent agent, ToolRegistry registry, AgentProperties props, Evaluator evaluator) {
        this.agent = agent;
        this.registry = registry;
        this.props = props;
        this.evaluator = evaluator;
        this.mapper = JsonMapper.builder().enable(SerializationFeature.INDENT_OUTPUT).build();
    }

    @Override
    public void run(ApplicationArguments arguments) throws Exception {
        Map<String, String> args = parse(arguments.getSourceArgs());
        try {
            if (args.containsKey("evaluate")) {
                exitCode = evaluator.run(args);
                return;
            }
            TimeWindow window = window(args);
            if (args.containsKey("tool")) {
                exitCode = runOneTool(args.get("tool"), args.getOrDefault("input", "{}"), window);
            } else if (args.containsKey("tools-only")) {
                exitCode = runAllTools(window);
            } else if (args.containsKey("symptom") && !args.get("symptom").isBlank()) {
                exitCode = diagnose(args.get("symptom"), args.getOrDefault("label", "adhoc"), window);
            } else {
                out.println("""
                        usage:
                          diagnose --symptom "orders failing with 503" [--since 15m | --start ISO --end ISO] [--label F05]
                          diagnose --tools-only [--since 15m | --start ISO --end ISO]
                          diagnose --tool <name> --input '<json>' [--since 15m | --start ISO --end ISO]
                        options: --provider anthropic|ollama  --agent.model=<id>  --agent.effort=low|medium|high|xhigh|max""");
                exitCode = 2;
            }
        } catch (IllegalArgumentException e) {
            out.println("error: " + e.getMessage());
            exitCode = 2;
        }
    }

    @Override
    public int getExitCode() {
        return exitCode;
    }

    private int diagnose(String symptom, String label, TimeWindow window) throws IOException {
        String provider = agent.provider().name();
        agent.provider().options(registry.callbacks());   // configuration errors stop here, before a run log exists
        if ("anthropic".equals(provider) && isBlank(System.getenv("ANTHROPIC_API_KEY"))) {
            out.println("error: set ANTHROPIC_API_KEY to run a diagnosis with Claude "
                    + "(--provider ollama uses a local model; --tools-only needs no model)");
            return 2;
        }
        out.println("Diagnosing \"" + symptom + "\" in " + window + " with " + provider + " / " + props.model()
                + ("anthropic".equals(provider) ? " (effort " + props.effort() + ")" : ""));
        RunLog run = agent.diagnose(label, symptom, window, out::println);
        Path file = writeRunLog(run);

        out.println();
        out.printf("=== %s: %s, %d requests, %d tool calls, %.1f s, est. $%.3f ===%n", label, run.status(),
                run.usage().requests(), run.usage().toolCalls(), run.durationMs() / 1000.0, run.usage().estimatedCostUsd());
        if (run.error() != null) {
            out.println("error: " + run.error());
        }
        if (run.diagnosis() != null) {
            printDiagnosis(run.diagnosis());
        }
        out.println("run log: " + file);
        return run.status() == RunLog.Status.DIAGNOSED ? 0 : 1;
    }

    private void printDiagnosis(JsonNode d) {
        out.println("Summary: " + d.path("summary").asString());
        for (JsonNode rc : d.path("root_causes")) {
            out.printf("%n#%d [%s] %s / %s (%s)%n   %s%n", rc.path("rank").asInt(), rc.path("confidence").asString(),
                    rc.path("service").asString(), rc.path("component").asString(), rc.path("category").asString(),
                    rc.path("cause").asString());
            rc.path("evidence").forEach(e -> out.println("   - " + e.asString()));
        }
        out.println("\nRecommended actions:");
        d.path("recommended_actions").forEach(a -> out.println("   - " + a.asString()));
    }

    private Path writeRunLog(RunLog run) throws IOException {
        Files.createDirectories(props.runsDir());
        String stamp = run.startedAt().truncatedTo(ChronoUnit.SECONDS).toString().replace(":", "");
        Path file = props.runsDir().resolve(stamp + "_" + run.label().replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
        mapper.writeValue(file.toFile(), run);
        return file;
    }

    private int runOneTool(String name, String inputJson, TimeWindow window) throws IOException {
        JsonNode input = mapper.readTree(inputJson);
        ToolOutcome outcome = registry.execute(name, input, window);
        out.println(outcome.content());
        return outcome.error() ? 1 : 0;
    }

    /** Smoke test: every read-only tool against the live backends, following ids found along the way. */
    private int runAllTools(TimeWindow window) {
        int failures = 0;
        failures += show("get_service_overview", "{}", window);
        failures += show("list_recent_changes", "{}", window);
        String logs = output("search_logs", "{\"min_level\":\"warn\",\"limit\":3}", window);
        failures += logs == null ? 1 : 0;
        Matcher svc = ERROR_SERVICE.matcher(logs == null ? "" : logs);
        failures += show("get_stack_trace", "{\"service\":\"" + (svc.find() ? svc.group(1) : "order-service") + "\"}", window);
        String traces = output("search_traces", "{\"limit\":3}", window);
        failures += traces == null ? 1 : 0;
        Matcher id = TRACE_ID.matcher(traces == null ? "" : traces);
        if (id.find()) {
            failures += show("get_trace", "{\"trace_id\":\"" + id.group(1) + "\"}", window);
        }
        failures += show("query_metrics", "{\"promql\":\"sum by (service_name) (rate(http_server_request_duration_seconds_count[1m]))\"}", window);
        failures += show("list_metric_names", "{\"contains\":\"db_client\"}", window);
        out.println(failures == 0 ? "\nAll tools ran without errors." : "\n" + failures + " tool call(s) returned errors.");
        return failures == 0 ? 0 : 1;
    }

    private int show(String tool, String input, TimeWindow window) {
        return output(tool, input, window) == null ? 1 : 0;
    }

    /** Prints a tool's result; returns null if it was an error. */
    private String output(String tool, String input, TimeWindow window) {
        ObjectNode node = (ObjectNode) mapper.readTree(input);   // Jackson 3: unchecked exceptions
        out.println("\n========== " + tool + " " + input);
        ToolOutcome outcome = registry.execute(tool, node, window);
        out.println(outcome.content());
        return outcome.error() ? null : outcome.content();
    }

    static TimeWindow window(Map<String, String> args) {
        if (args.containsKey("start") || args.containsKey("end")) {
            if (!args.containsKey("start") || !args.containsKey("end")) {
                throw new IllegalArgumentException("--start and --end go together");
            }
            return new TimeWindow(TimeWindow.parseInstant(args.get("start")), TimeWindow.parseInstant(args.get("end")));
        }
        return TimeWindow.ending(Instant.now().truncatedTo(ChronoUnit.SECONDS),
                TimeWindow.parseDuration(args.getOrDefault("since", "15m")));
    }

    /** Accepts {@code --key=value}, {@code --key value} and bare {@code --flag}; skips Spring properties. */
    static Map<String, String> parse(String[] argv) {
        Map<String, String> m = new HashMap<>();
        for (int i = 0; i < argv.length; i++) {
            String a = argv[i];
            if (!a.startsWith("--")) {
                continue;
            }
            String key = a.substring(2);
            String value = "";
            int eq = key.indexOf('=');
            if (eq >= 0) {
                value = key.substring(eq + 1);
                key = key.substring(0, eq);
            } else if (i + 1 < argv.length && !argv[i + 1].startsWith("--")) {
                value = argv[++i];
            }
            if (!key.contains(".")) {
                m.put(key, value);
            }
        }
        return m;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
