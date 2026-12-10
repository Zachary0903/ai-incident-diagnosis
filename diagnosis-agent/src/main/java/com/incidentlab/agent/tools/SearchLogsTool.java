package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.LokiClient;
import com.incidentlab.agent.observability.LokiClient.LogEntry;
import com.incidentlab.agent.observability.PrometheusClient.Sample;
import com.incidentlab.agent.observability.PrometheusClient.Series;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Log search that groups similar records, so thousands of identical errors cost a few lines.
 *
 * <p>Stack traces are dropped in the query ({@code keep} below): each Java error log carries a
 * ~10 KB trace, which would dominate the result. {@link StackTraceTool} fetches one on demand.
 */
@Component
public class SearchLogsTool implements AgentTool {

    static final int SCAN_LIMIT = 2000;
    static final int MAX_GROUPS = 15;
    static final String KEEP = " | keep service_name, detected_level, scope_name, exception_type, exception_message, trace_id";

    private final LokiClient loki;

    public SearchLogsTool(LokiClient loki) {
        this.loki = loki;
    }

    @Override
    public String name() {
        return "search_logs";
    }

    @Override
    public String description() {
        return "Searches application logs and groups similar records: for each group, the count, first/last time, "
                + "service, level, logger, message and exception type/message, plus an example trace id; then the "
                + "most recent individual records. Use it to find errors and warnings (exceptions, timeouts, pool "
                + "exhaustion, leak warnings) and how many requests they affect. Stack traces are not included; use "
                + "get_stack_trace for the code location.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props(
                "service", Schemas.string("Only this service, e.g. order-service. Omit for all services."),
                "min_level", Schemas.enumOf("Lowest severity to include (default warn).", "error", "warn", "info", "debug"),
                "contains", Schemas.string("Case-insensitive text that must appear in the message, logger or exception."),
                "start", Schemas.string(Schemas.START_DESC),
                "end", Schemas.string(Schemas.END_DESC),
                "limit", Schemas.integer("Number of most recent individual records to list (default 10, max 30)."));
    }

    @Override
    public String execute(ToolInput input) {
        String service = input.text("service").orElse(null);
        String level = input.text("min_level").orElse("warn");
        String contains = input.text("contains").orElse(null);
        int limit = input.integer("limit", 10, 0, 30);
        TimeWindow w = input.window();

        String filter = LogQueries.selector(service) + LogQueries.minLevel(level)
                + (contains == null ? "" : LogQueries.contains(contains));
        StringBuilder out = new StringBuilder();
        out.append("Logs with level >= ").append(level).append(service == null ? ", all services" : ", service " + service)
                .append(contains == null ? "" : ", containing '" + contains + "'")
                .append(", ").append(Format.time(w.start())).append(" .. ").append(Format.time(w.end())).append("\n");

        long total = appendCounts(out, filter, w);
        if (total == 0) {
            return out.append("No records.\n").toString();
        }

        List<LogEntry> matched = loki.query(filter + KEEP, w, SCAN_LIMIT).stream()
                .map(e -> new LogEntry(e.timestamp(), e.fields(), LogQueries.originalLine(e.line())))
                .toList();
        Map<String, Group> groups = new LinkedHashMap<>();
        for (LogEntry e : matched) {
            groups.computeIfAbsent(groupKey(e), k -> new Group(e)).add(e);
        }
        List<Group> sorted = new ArrayList<>(groups.values());
        sorted.sort(Comparator.comparingInt((Group g) -> g.count).reversed());
        out.append("\nMessage groups (").append(groups.size()).append(", largest first)");
        if (matched.size() >= SCAN_LIMIT) {
            out.append(", from the newest ").append(SCAN_LIMIT).append(" records only (counts and times above are exact)");
        }
        out.append(":\n");
        for (Group g : sorted.subList(0, Math.min(MAX_GROUPS, sorted.size()))) {
            out.append("- ").append(g.count).append("x  ").append(Format.time(g.first)).append(" .. ")
                    .append(Format.time(g.last)).append("\n    ").append(describe(g.example));
            String trace = visibleTraceId(g.example);
            if (trace != null) {
                out.append("\n    example trace_id=").append(trace);
            }
            out.append("\n");
        }
        if (sorted.size() > MAX_GROUPS) {
            out.append("... ").append(sorted.size() - MAX_GROUPS).append(" smaller groups not shown\n");
        }

        if (limit > 0) {
            out.append("\nMost recent ").append(Math.min(limit, matched.size())).append(" records:\n");
            for (LogEntry e : matched.subList(0, Math.min(limit, matched.size()))) {
                out.append("- ").append(Format.time(e.timestamp())).append("  ").append(describe(e));
                String trace = visibleTraceId(e);
                if (trace != null) {
                    out.append("  trace_id=").append(trace);
                }
                out.append("\n");
            }
        }
        return out.toString();
    }

    /**
     * Exact record counts per service and level from a Loki metric query (not capped like the
     * record fetch), with the first and last bucket that had records. Returns the total.
     */
    private long appendCounts(StringBuilder out, String filter, TimeWindow w) {
        Duration step = Duration.ofSeconds(Math.max(15, w.length().toSeconds() / 60));
        List<Series> counts = loki.metricRange("sum by (service_name, detected_level) (count_over_time("
                + filter + " [" + step.toSeconds() + "s]))", w, step);
        long total = 0;
        StringBuilder rows = new StringBuilder();
        for (Series s : counts) {
            long sum = 0;
            double peak = 0;
            Instant first = null;
            Instant last = null;
            for (Sample x : s.samples()) {
                if (x.value() > 0) {
                    sum += Math.round(x.value());
                    peak = Math.max(peak, x.value());
                    first = first == null ? x.time() : first;
                    last = x.time();
                }
            }
            if (sum == 0) {
                continue;
            }
            total += sum;
            rows.append("  ").append(s.label("service_name")).append(" ").append(s.label("detected_level").toUpperCase(Locale.ROOT))
                    .append(": ").append(String.format(Locale.ROOT, "%,d", sum)).append(" records, first between ")
                    .append(Format.hms(first.minus(step))).append(" and ").append(Format.hms(first))
                    .append(", last between ").append(Format.hms(last.minus(step))).append(" and ").append(Format.hms(last))
                    .append(", peak ").append(Format.num(peak)).append(" per ").append(step.toSeconds()).append("s\n");
        }
        out.append(String.format(Locale.ROOT, "%,d", total)).append(" records in total");
        out.append(total == 0 ? ".\n" : ":\n").append(rows);
        return total;
    }

    static String describe(LogEntry e) {
        StringBuilder sb = new StringBuilder();
        sb.append(e.service()).append(" ").append(e.level().toUpperCase(Locale.ROOT)).append(" ")
                .append(Format.logger(e.logger())).append(": ").append(Format.truncate(e.line(), 300));
        if (e.exceptionType() != null) {
            sb.append(" | exception ").append(e.exceptionType());
            if (e.exceptionMessage() != null) {
                sb.append(": ").append(Format.truncate(e.exceptionMessage(), 300));
            }
        }
        return sb.toString();
    }

    /** Change events are written by the lab's admin requests; their trace ids are not evidence. */
    static String visibleTraceId(LogEntry e) {
        return LogQueries.CHANGE_LOGGER.equals(e.logger()) ? null : e.traceId();
    }

    private static String groupKey(LogEntry e) {
        return String.join("|", String.valueOf(e.service()), e.level(), String.valueOf(e.logger()),
                Format.signature(e.line()), String.valueOf(e.exceptionType()), Format.signature(e.exceptionMessage()));
    }

    private static final class Group {
        final LogEntry example;
        int count;
        Instant first;
        Instant last;

        Group(LogEntry example) {
            this.example = example;
        }

        void add(LogEntry e) {
            count++;
            first = first == null || e.timestamp().isBefore(first) ? e.timestamp() : first;
            last = last == null || e.timestamp().isAfter(last) ? e.timestamp() : last;
        }
    }
}
