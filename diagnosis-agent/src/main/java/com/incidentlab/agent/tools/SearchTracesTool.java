package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.TempoClient;
import com.incidentlab.agent.observability.TempoClient.TraceSummary;
import com.incidentlab.agent.observability.TimeWindow;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Finds the slowest matching traces. Tempo cannot sort: it stops at its result limit and returns
 * whichever matches it found first. So while a search fills that limit, it is repeated with a
 * higher minimum trace duration, until everything above that minimum fits in one result.
 */
@Component
public class SearchTracesTool implements AgentTool {

    static final int MAX_LIMIT = 25;
    /** Results per Tempo query; larger than {@link #MAX_LIMIT}, so every repeat narrows the search. */
    static final int BATCH = 100;
    static final int MAX_QUERIES = 10;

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

        Slowest result = slowest(input, w, limit);
        List<TraceSummary> found = result.traces();

        StringBuilder out = new StringBuilder();
        out.append(result.allMatches() ? "" : "At least ").append(found.size())
                .append(" traces matched ").append(traceql).append(" between ")
                .append(Format.time(w.start())).append(" and ").append(Format.time(w.end()));
        if (found.isEmpty()) {
            return out.append(".\n").toString();
        }
        int shown = Math.min(limit, found.size());
        out.append(result.exact() ? "; slowest " + shown + ":\n"
                : "; " + shown + " of them (a sample, slower ones may exist; narrow the search):\n");
        for (TraceSummary t : found.subList(0, shown)) {
            out.append("- ").append(t.traceId()).append("  ").append(Format.time(t.start())).append("  ")
                    .append(Format.padLeft(t.durationMs() + " ms", 9)).append("  ")
                    .append(t.rootService()).append(" ").append(t.rootName()).append("\n");
        }
        return out.toString();
    }

    /**
     * @param traces     matching traces seen, slowest first, without admin traces
     * @param allMatches whether {@code traces} holds every match
     * @param exact      whether the first {@code limit} traces are the slowest matches
     */
    private record Slowest(List<TraceSummary> traces, boolean allMatches, boolean exact) {
    }

    private Slowest slowest(ToolInput input, TimeWindow w, int limit) {
        Map<String, TraceSummary> seen = new LinkedHashMap<>();
        long floorMs = 0;
        for (int query = 1; ; query++) {
            List<TraceSummary> batch = tempo.search(traceQl(input, floorMs), w, BATCH);
            batch.stream().filter(t -> !AdminTraffic.isAdmin(t.rootName())).forEach(t -> seen.put(t.traceId(), t));
            List<TraceSummary> sorted = new ArrayList<>(seen.values());
            sorted.sort(Comparator.comparingLong(TraceSummary::durationMs).reversed());
            if (batch.size() < BATCH) {
                return new Slowest(sorted, query == 1, true);
            }
            // At least `limit` traces are this slow, so nothing faster can be among the slowest `limit`.
            long nextFloorMs = sorted.size() < limit ? floorMs : sorted.get(limit - 1).durationMs();
            if (nextFloorMs <= floorMs || query == MAX_QUERIES) {
                return new Slowest(sorted, false, false);
            }
            floorMs = nextFloorMs;
        }
    }

    static String traceQl(ToolInput input) {
        return traceQl(input, 0);
    }

    private static String traceQl(ToolInput input, long minTraceMs) {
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
        if (minTraceMs > 0) {
            conditions.add("traceDuration >= " + minTraceMs + "ms");
        }
        return conditions.isEmpty() ? "{ }" : "{ " + String.join(" && ", conditions) + " }";
    }
}
