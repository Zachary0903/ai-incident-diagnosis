package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.TempoClient;
import com.incidentlab.agent.observability.TempoClient.TraceSummary;
import com.incidentlab.agent.observability.TimeWindow;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class SearchTracesTool implements AgentTool {

    static final int MAX_LIMIT = 25;

    private final TempoClient tempo;

    public SearchTracesTool(TempoClient tempo) {
        this.tempo = tempo;
    }

    @Override
    public String name() {
        return "search_traces";
    }

    @Override
    public String description() {
        return "Finds distributed traces that contain a matching span (by service, span name, minimum duration, "
                + "error status), slowest first, with each trace's id, start time, total duration and root request. "
                + "Use it to get concrete slow or failing requests, then open one with get_trace.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props(
                "service", Schemas.string("Service that emitted the matching span, e.g. inventory-service."),
                "span_name", Schemas.string("Exact span name, e.g. 'POST /inventory/reserve' or 'SELECT inventory.stock_movement'."),
                "min_duration_ms", Schemas.integer("Only spans at least this slow."),
                "errors_only", Schemas.bool("Only spans with error status."),
                "start", Schemas.string(Schemas.START_DESC),
                "end", Schemas.string(Schemas.END_DESC),
                "limit", Schemas.integer("Traces to return (default 10, max 25)."));
    }

    @Override
    public String execute(ToolInput input) {
        String traceql = traceQl(input);
        int limit = input.integer("limit", 10, 1, MAX_LIMIT);
        TimeWindow w = input.window();

        // ask for extra results: admin traces are dropped afterwards
        List<TraceSummary> found = new ArrayList<>(tempo.search(traceql, w, Math.min(100, limit * 4)));
        found.removeIf(t -> AdminTraffic.isAdmin(t.rootName()));
        found.sort(Comparator.comparingLong(TraceSummary::durationMs).reversed());

        StringBuilder out = new StringBuilder();
        out.append(found.size()).append(" traces matched ").append(traceql).append(" between ")
                .append(Format.time(w.start())).append(" and ").append(Format.time(w.end()));
        if (found.isEmpty()) {
            return out.append(".\n").toString();
        }
        out.append("; slowest ").append(Math.min(limit, found.size())).append(":\n");
        for (TraceSummary t : found.subList(0, Math.min(limit, found.size()))) {
            out.append("- ").append(t.traceId()).append("  ").append(Format.time(t.start())).append("  ")
                    .append(Format.padLeft(t.durationMs() + " ms", 9)).append("  ")
                    .append(t.rootService()).append(" ").append(t.rootName()).append("\n");
        }
        return out.toString();
    }

    static String traceQl(ToolInput input) {
        List<String> conditions = new ArrayList<>();
        input.text("service").ifPresent(s -> conditions.add("resource.service.name = \"" + LogQueries.escape(s) + "\""));
        input.text("span_name").ifPresent(s -> conditions.add("name = \"" + LogQueries.escape(s) + "\""));
        int minMs = input.integer("min_duration_ms", 0, 0, Integer.MAX_VALUE);
        if (minMs > 0) {
            conditions.add("duration >= " + minMs + "ms");
        }
        if (input.bool("errors_only", false)) {
            conditions.add("status = error");
        }
        return conditions.isEmpty() ? "{ }" : "{ " + String.join(" && ", conditions) + " }";
    }
}
