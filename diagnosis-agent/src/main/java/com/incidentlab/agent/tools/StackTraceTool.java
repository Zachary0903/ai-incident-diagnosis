package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.LokiClient;
import com.incidentlab.agent.observability.LokiClient.LogEntry;
import com.incidentlab.agent.observability.TimeWindow;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** The most recent stack trace for an error, trimmed to the frames that locate the bug. */
@Component
public class StackTraceTool implements AgentTool {

    static final int SCAN_LIMIT = 200;
    static final int MAX_LINES = 60;
    static final String APP_PACKAGE = "com.incidentlab";

    private final LokiClient loki;

    public StackTraceTool(LokiClient loki) {
        this.loki = loki;
    }

    @Override
    public String name() {
        return "get_stack_trace";
    }

    @Override
    public String description() {
        return "Returns the most recent stack trace logged by a service (optionally for one exception type or "
                + "containing some text), trimmed to the top frames, every 'Caused by' and every application frame "
                + "(com.incidentlab.*) with file and line number. Call it after search_logs shows an exception, to "
                + "find where in the code it is thrown.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props(
                "service", Schemas.string("Service that logged the error, e.g. order-service."),
                "exception_type", Schemas.string("Exact exception class, e.g. java.lang.NullPointerException."),
                "contains", Schemas.string("Case-insensitive text that must appear in the log message or exception message."),
                "start", Schemas.string(Schemas.START_DESC),
                "end", Schemas.string(Schemas.END_DESC));
    }

    @Override
    public List<String> requiredInputs() {
        return List.of("service");
    }

    @Override
    public String execute(ToolInput input) {
        String service = input.requiredText("service");
        String type = input.text("exception_type").orElse(null);
        String contains = input.text("contains").orElse(null);
        TimeWindow w = input.window();

        String logql = LogQueries.selector(service) + " | exception_stacktrace!=\"\""
                + (type == null ? "" : " | exception_type=\"" + LogQueries.escape(type) + "\"")
                + (contains == null ? "" : LogQueries.contains(contains))
                + " | keep service_name, detected_level, scope_name, exception_type, exception_message, exception_stacktrace, trace_id";
        List<LogEntry> entries = loki.query(logql, w, SCAN_LIMIT).stream()
                .map(e -> new LogEntry(e.timestamp(), e.fields(), LogQueries.originalLine(e.line())))
                .toList();
        if (entries.isEmpty()) {
            return "No stack traces from " + service + (type == null ? "" : " for " + type)
                    + " between " + Format.time(w.start()) + " and " + Format.time(w.end()) + ".";
        }
        LogEntry e = entries.get(0);
        StringBuilder out = new StringBuilder();
        out.append(entries.size() >= SCAN_LIMIT ? SCAN_LIMIT + "+" : String.valueOf(entries.size()))
                .append(" matching records with stack traces; most recent at ").append(Format.time(e.timestamp())).append(":\n")
                .append(SearchLogsTool.describe(e)).append("\n");
        String trace = SearchLogsTool.visibleTraceId(e);
        if (trace != null) {
            out.append("trace_id=").append(trace).append("\n");
        }
        out.append("\n").append(trim(e.stackTrace()));
        return out.toString();
    }

    /** Keeps exception headers, the first frames of each, and all application frames. */
    static String trim(String stack) {
        String[] lines = stack.replace("\r", "").split("\n");
        StringBuilder out = new StringBuilder();
        int kept = 0;
        int omitted = 0;
        int framesSinceHeader = 0;
        for (String raw : lines) {
            String line = raw.stripTrailing();
            boolean frame = line.stripLeading().startsWith("at ");
            boolean keep;
            if (!frame) {
                keep = true;               // exception header, "Caused by:", "... N more"
                framesSinceHeader = 0;
            } else {
                framesSinceHeader++;
                keep = framesSinceHeader <= 3 || line.contains(APP_PACKAGE);
            }
            if (keep && kept < MAX_LINES) {
                if (omitted > 0) {
                    out.append("\t... ").append(omitted).append(" framework frames omitted\n");
                    omitted = 0;
                }
                out.append(line).append("\n");
                kept++;
            } else {
                omitted++;
            }
        }
        if (omitted > 0) {
            out.append("\t... ").append(omitted).append(" more lines omitted\n");
        }
        return out.toString();
    }
}
