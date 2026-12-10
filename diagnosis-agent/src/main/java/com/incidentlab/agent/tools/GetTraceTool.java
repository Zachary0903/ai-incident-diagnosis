package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.TempoClient;
import com.incidentlab.agent.observability.TempoClient.Span;
import com.incidentlab.agent.observability.TempoClient.SpanEvent;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** A trace as an indented span tree with timings, errors and the attributes that matter. */
@Component
public class GetTraceTool implements AgentTool {

    static final int MAX_SPANS = 80;
    static final int MAX_DEPTH = 14;
    /** Shown in this order when present. */
    static final List<String> ATTRIBUTES = List.of("http.response.status_code", "server.address", "db.operation",
            "db.sql.table", "db.statement", "messaging.destination.name", "messaging.operation", "error.type");
    static final String NOT_FOUND = "Trace %s not found. Trace ids come from search_traces or from log records.";
    private static final Pattern TRACE_ID = Pattern.compile("[0-9a-fA-F]{1,32}");

    private final TempoClient tempo;

    public GetTraceTool(TempoClient tempo) {
        this.tempo = tempo;
    }

    @Override
    public String name() {
        return "get_trace";
    }

    @Override
    public String description() {
        return "Shows one trace as a span tree: per span its start offset, duration, service, kind, name, error "
                + "status, key attributes (HTTP status, peer, SQL statement, Kafka topic) and exception events. "
                + "'self' marks time a span spent outside its child spans (e.g. waiting on an uninstrumented "
                + "call). Use it to see where a slow or failing request spends its time and which service fails first.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props("trace_id", Schemas.string("Hex trace id, from search_traces or a log record."));
    }

    @Override
    public List<String> requiredInputs() {
        return List.of("trace_id");
    }

    @Override
    public String execute(ToolInput input) {
        String id = input.requiredText("trace_id").toLowerCase();
        if (!TRACE_ID.matcher(id).matches()) {
            throw new IllegalArgumentException("trace_id must be hexadecimal, up to 32 characters");
        }
        Optional<List<Span>> trace = tempo.getTrace(id);
        if (trace.isEmpty() || trace.get().stream().anyMatch(AdminTraffic::isAdmin)) {
            return String.format(NOT_FOUND, id);
        }
        return render(id, trace.get());
    }

    static String render(String traceId, List<Span> spans) {
        Map<String, Span> byId = new HashMap<>();
        spans.forEach(s -> byId.put(s.spanId(), s));
        Map<String, List<Span>> children = new HashMap<>();
        List<Span> roots = new ArrayList<>();
        for (Span s : spans) {
            if (s.parentSpanId() == null || !byId.containsKey(s.parentSpanId())) {
                roots.add(s);
            } else {
                children.computeIfAbsent(s.parentSpanId(), k -> new ArrayList<>()).add(s);
            }
        }
        Comparator<Span> byStart = Comparator.comparingLong(Span::startNanos);
        roots.sort(byStart);
        children.values().forEach(l -> l.sort(byStart));

        long t0 = spans.stream().mapToLong(Span::startNanos).min().orElse(0);
        long tEnd = spans.stream().mapToLong(Span::endNanos).max().orElse(0);
        Set<String> services = new LinkedHashSet<>();
        roots.forEach(r -> services.add(r.service()));
        spans.forEach(s -> services.add(s.service()));
        long errors = spans.stream().filter(Span::error).count();

        StringBuilder out = new StringBuilder();
        out.append("Trace ").append(traceId).append(": ").append(spans.size()).append(" spans, ")
                .append(Format.num((tEnd - t0) / 1e6)).append(" ms end to end, ").append(errors).append(" with errors, services: ")
                .append(String.join(", ", services)).append("\n");
        if (roots.size() > 1) {
            out.append("(").append(roots.size()).append(" root spans: some parents are missing or still in flight)\n");
        }
        out.append("Columns: start offset, duration, service, kind, name, details\n");
        int[] printed = {0};
        for (Span root : roots) {
            append(out, root, 0, t0, children, printed);
        }
        if (printed[0] < spans.size()) {
            out.append("... ").append(spans.size() - printed[0]).append(" more spans not shown\n");
        }
        return out.toString();
    }

    private static void append(StringBuilder out, Span s, int depth, long t0, Map<String, List<Span>> children, int[] printed) {
        if (printed[0] >= MAX_SPANS) {
            return;
        }
        printed[0]++;
        List<Span> kids = children.getOrDefault(s.spanId(), List.of());
        out.append("  ".repeat(Math.min(depth, MAX_DEPTH)))
                .append("+").append(Format.num((s.startNanos() - t0) / 1e6)).append("ms ")
                .append(Format.num(s.durationMs())).append("ms ")
                .append(s.service()).append(" ").append(s.kind()).append(" ").append(s.name());
        if (s.error()) {
            out.append(" [ERROR").append(s.statusMessage().isBlank() ? "" : ": " + Format.truncate(s.statusMessage(), 160)).append("]");
        }
        for (String key : ATTRIBUTES) {
            String v = s.attributes().get(key);
            if (v != null && !v.isBlank()) {
                out.append(" ").append(key).append("=").append(Format.truncate(v, key.equals("db.statement") ? 160 : 80));
            }
        }
        for (SpanEvent ev : s.events()) {
            if ("exception".equals(ev.name())) {
                out.append(" exception=").append(ev.attributes().getOrDefault("exception.type", "?"));
                String msg = ev.attributes().get("exception.message");
                if (msg != null) {
                    out.append(": ").append(Format.truncate(msg, 160));
                }
            }
        }
        if (!kids.isEmpty()) {
            double self = selfTimeMs(s, kids);
            if (self >= 100 && self >= 0.5 * s.durationMs()) {
                out.append(" self=").append(Format.num(self)).append("ms");
            }
        }
        out.append("\n");
        for (Span k : kids) {
            append(out, k, depth + 1, t0, children, printed);
        }
    }

    /** Span time not covered by any child span (children may overlap). */
    static double selfTimeMs(Span parent, List<Span> kids) {
        long covered = 0;
        long cursor = parent.startNanos();
        for (Span k : kids) {                 // kids are sorted by start
            long from = Math.max(cursor, Math.max(k.startNanos(), parent.startNanos()));
            long to = Math.min(k.endNanos(), parent.endNanos());
            if (to > from) {
                covered += to - from;
                cursor = to;
            }
        }
        return (parent.endNanos() - parent.startNanos() - covered) / 1e6;
    }
}
