package com.incidentlab.agent.baseline;

import com.incidentlab.agent.agent.RunLog;
import com.incidentlab.agent.observability.LokiClient;
import com.incidentlab.agent.observability.LokiClient.LogEntry;
import com.incidentlab.agent.observability.PrometheusClient;
import com.incidentlab.agent.observability.PrometheusClient.Sample;
import com.incidentlab.agent.observability.PrometheusClient.Series;
import com.incidentlab.agent.observability.TempoClient;
import com.incidentlab.agent.observability.TempoClient.Span;
import com.incidentlab.agent.observability.TempoClient.TraceSummary;
import com.incidentlab.agent.observability.TimeWindow;
import com.incidentlab.agent.tools.ServiceOverviewTool;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.DoublePredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The evaluation's baseline: the checks an on-call runbook would list, with no model involved.
 * It gets what the agent gets (symptom, window, the same telemetry, and the same facts about the
 * system) and answers in the same format.
 *
 * <p>Each rule compares the first quarter of the window with the last quarter, so it needs a
 * window that starts healthy:
 * <ol>
 *   <li>a connection pool that is full with requests waiting: a resource leak</li>
 *   <li>an exception that was not there before: a code regression at its first application frame</li>
 *   <li>a growing consumer backlog: a consumer that became too slow</li>
 *   <li>an endpoint that became slow: the span in its slow traces with the most time of its own</li>
 * </ol>
 * Findings are ranked by a fixed score per rule, raised when the rule fits the wording of the
 * symptom. A change to the same service just before the onset is added to the explanation.
 */
@Component
public class RuleBasedDiagnoser {

    public static final String PROVIDER = "rules";
    static final String VERSION = "rules-v1";

    private static final Duration STEP = Duration.ofSeconds(15);
    private static final Duration CHANGE_LOOKBACK = Duration.ofMinutes(3);
    private static final int SYMPTOM_BONUS = 30;
    private static final int SAMPLE_TRACES = 5;

    /** Calls without a span of their own. The agent's system prompt states the same facts. */
    private static final Map<String, String> EXTERNAL_CALLS = Map.of(
            "inventory-service POST /inventory/reserve", "external warehouse API",
            "notification-service order-created process", "external email provider");

    /** Exceptions that report trouble with something the service depends on, not a bug in the code that threw them. */
    private static final Pattern DEPENDENCY_EXCEPTION = Pattern.compile(
            "Timeout|Connect|CannotCreateTransaction|ResourceAccess|HttpServerError|TransientConnection");
    private static final Pattern APP_FRAME = Pattern.compile("at (?:[\\w.]+/)?com\\.incidentlab\\.([\\w.$]+)\\(([^)]*)\\)");
    private static final String LEAK_LOGGER = "com.zaxxer.hikari.pool.ProxyLeakTask";

    private enum Kind { ERRORS, LATENCY, DELAY }

    private static final Map<Kind, Pattern> SYMPTOM_WORDS = Map.of(
            Kind.ERRORS, Pattern.compile("fail|error|\\b5\\d\\d\\b", Pattern.CASE_INSENSITIVE),
            Kind.LATENCY, Pattern.compile("slow|latency|timeout|timing out", Pattern.CASE_INSENSITIVE),
            Kind.DELAY, Pattern.compile("\\blate\\b|delay|behind|not arriv", Pattern.CASE_INSENSITIVE));

    private final PrometheusClient prometheus;
    private final LokiClient loki;
    private final TempoClient tempo;

    public RuleBasedDiagnoser(PrometheusClient prometheus, LokiClient loki, TempoClient tempo) {
        this.prometheus = prometheus;
        this.loki = loki;
        this.tempo = tempo;
    }

    private record Finding(Kind kind, int score, String service, String component, String category, String cause,
                           boolean located, Instant onset, List<String> evidence) {
    }

    private record Change(Instant time, String service, String text) {
    }

    public RunLog diagnose(String label, String symptom, TimeWindow window) {
        Instant startedAt = Instant.now();
        RunLog.Status status = RunLog.Status.NO_DIAGNOSIS;
        String error = null;
        ObjectNode diagnosis = null;
        try {
            List<Finding> findings = new ArrayList<>();
            findings.addAll(exhaustedPools(window));
            findings.addAll(newExceptions(window));
            findings.addAll(growingBacklogs(window));
            findings.addAll(slowEndpoints(window));
            if (findings.isEmpty()) {
                error = "no rule matched";
            } else {
                diagnosis = report(symptom, findings, changes(window));
                status = RunLog.Status.DIAGNOSED;
            }
        } catch (RuntimeException e) {
            status = RunLog.Status.FAILED;
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
        }
        return new RunLog(label, symptom, window.start(), window.end(), PROVIDER, VERSION, null, startedAt,
                Duration.between(startedAt, Instant.now()).toMillis(), status, error, diagnosis,
                new RunLog.Usage(0, 0, 0, 0, 0, 0, 0), List.of());
    }

    // ---------------------------------------------------------------- rules

    private List<Finding> exhaustedPools(TimeWindow w) {
        Map<String, Series> used = byLabel(range("max by (service_name) (db_client_connections_usage{state=\"used\"})", w));
        Map<String, Series> max = byLabel(range("max by (service_name) (db_client_connections_max)", w));
        Map<String, Series> waiting = byLabel(range("max by (service_name) (db_client_connections_pending_requests)", w));
        List<Finding> findings = new ArrayList<>();
        for (String service : used.keySet()) {
            double limit = max.containsKey(service) ? late(max.get(service), w) : Double.NaN;
            double inUse = late(used.get(service), w);
            double queued = waiting.containsKey(service) ? late(waiting.get(service), w) : 0;
            if (!(inUse >= limit && queued > 0)) {
                continue;
            }
            List<String> evidence = new ArrayList<>(List.of(String.format(Locale.ROOT,
                    "Pool in use: %.0f of %.0f, %.0f requests waiting; before: %.0f in use", inUse, limit, queued,
                    early(used.get(service), w))));
            List<LogEntry> leaks = loki.query(selector(service) + " | scope_name=\"" + LEAK_LOGGER + "\"", w, 50);
            String holder = leaks.stream().map(e -> appFrame(e.stackTrace())).flatMap(Optional::stream).findFirst().orElse(null);
            if (!leaks.isEmpty()) {
                evidence.add(leaks.size() + " connection leak warnings" + (holder == null ? "" : " pointing at " + holder));
            }
            findings.add(new Finding(Kind.ERRORS, 100, service, holder == null ? "database connection pool" : holder,
                    "resource-leak", "Connections leak: " + (holder == null ? "some code" : holder)
                    + " takes database connections and never returns them, so the pool is exhausted and requests time out "
                    + "waiting for one.", holder != null, onset(used.get(service), w, v -> v >= limit), evidence));
        }
        return findings;
    }

    private List<Finding> newExceptions(TimeWindow w) {
        List<Series> counts = loki.metricRange("sum by (service_name, exception_type) (count_over_time("
                + "{service_name=~\".+\"} | exception_type!=\"\" | scope_name!=\"" + LEAK_LOGGER + "\" [15s]))", w, STEP);
        List<Finding> findings = new ArrayList<>();
        for (Series s : counts) {
            // log counts have no sample while nothing is logged, so compare sums rather than medians
            double before = sum(s, earlyWindow(w));
            double after = sum(s, lateWindow(w));
            if (after < 5 || after < 3 * before) {
                continue;
            }
            String service = s.label("service_name");
            String type = s.label("exception_type");
            String shortType = type.substring(type.lastIndexOf('.') + 1);
            boolean dependency = DEPENDENCY_EXCEPTION.matcher(shortType).find();
            List<LogEntry> examples = loki.query(selector(service) + " | exception_type=\"" + type + "\"", w, 20);
            String frame = examples.stream().map(e -> appFrame(e.stackTrace())).flatMap(Optional::stream).findFirst().orElse(null);
            String message = examples.stream().map(LogEntry::exceptionMessage).filter(m -> m != null).findFirst().orElse("no message");
            findings.add(new Finding(Kind.ERRORS, dependency ? 40 : 80, service, frame == null ? shortType : frame,
                    dependency ? "downstream-latency" : "code-regression",
                    (dependency ? "Calls to a dependency fail with " : "The code throws a new ") + shortType + " (" + message + ")"
                            + (frame == null ? "." : " in " + frame + "."),
                    frame != null, onset(s, w, v -> v > 0),
                    List.of(String.format(Locale.ROOT, "%s in %s: %.0f in the last quarter of the window, %.0f in the first",
                            type, service, after, before))));
        }
        return findings;
    }

    private List<Finding> growingBacklogs(TimeWindow w) {
        List<Finding> findings = new ArrayList<>();
        for (Series lag : range("sum by (consumergroup, topic) (kafka_consumergroup_lag)", w)) {
            double before = early(lag, w);
            double after = late(lag, w);
            if (!(after > before + 100)) {
                continue;
            }
            String service = lag.label("consumergroup");   // in this system a group is named after its service
            String topic = lag.label("topic");
            List<String> evidence = new ArrayList<>(List.of(String.format(Locale.ROOT,
                    "Lag of group %s on %s grew from %.0f to %.0f messages", service, topic, before, after)));
            String component = "consumer of " + topic;
            String cause = "The consumer no longer keeps up with " + topic + ", so messages wait longer and longer.";
            boolean located = false;
            Span slow = slowest(service, "span.messaging.destination.name = \"" + topic + "\" && kind = consumer", 100, w,
                    s -> s.service().equals(service) && s.kind().equals("CONSUMER"));
            if (slow != null) {
                String where = describe(slow);
                component = where;
                cause = String.format(Locale.ROOT, "Processing one message became slow (%.0f ms) because of the %s, so the "
                        + "consumer no longer keeps up with %s and messages wait longer and longer.", slow.durationMs(), where, topic);
                located = true;
                evidence.add(String.format(Locale.ROOT, "%s takes %.0f ms per message", where, slow.durationMs()));
            }
            findings.add(new Finding(Kind.DELAY, 70, service, component, located ? "downstream-latency" : "messaging", cause,
                    located, onset(lag, w, v -> v > before + 50), evidence));
        }
        return findings;
    }

    private List<Finding> slowEndpoints(TimeWindow w) {
        String by = "service_name, http_request_method, http_route";
        Map<String, List<Series>> slow = new LinkedHashMap<>();
        for (Series p95 : range("histogram_quantile(0.95, sum by (le, " + by + ") (rate("
                + "http_server_request_duration_seconds_bucket{" + ServiceOverviewTool.ROUTE_FILTER + "}[1m])))", w)) {
            double before = early(p95, w);
            if (late(p95, w) > Math.max(2 * before, before + 0.1)) {
                slow.computeIfAbsent(p95.label("service_name"), k -> new ArrayList<>()).add(p95);
            }
        }
        // a slow service that calls another slow service is only passing the delay on
        Set<String> passingOn = new HashSet<>();
        for (Series call : range("sum by (service_name, server_address) (rate(http_client_request_duration_seconds_count[1m]))", w)) {
            if (slow.containsKey(call.label("server_address"))) {
                passingOn.add(call.label("service_name"));
            }
        }
        List<Finding> findings = new ArrayList<>();
        slow.forEach((service, endpoints) -> {
            if (passingOn.contains(service)) {
                return;
            }
            for (Series p95 : endpoints) {
                double before = early(p95, w);
                double after = late(p95, w);
                String endpoint = p95.label("http_request_method") + " " + p95.label("http_route");
                List<String> evidence = new ArrayList<>(List.of(String.format(Locale.ROOT, "%s %s p95 rose from %.0f to %.0f ms",
                        service, endpoint, before * 1000, after * 1000)));
                Instant onset = onset(p95, w, v -> v > before + (after - before) / 4);
                Span span = slowest(service, "name = \"" + endpoint + "\"", Math.round(after * 500), w,
                        s -> s.service().equals(service) && s.name().equals(endpoint));
                boolean query = span != null && span.attributes().containsKey("db.statement");
                boolean external = span != null && EXTERNAL_CALLS.containsKey(key(span));
                if (span != null) {
                    evidence.add(String.format(Locale.ROOT, "In slow traces most time is spent in %s (%.0f ms)", describe(span), span.durationMs()));
                }
                if (query) {
                    findings.add(new Finding(Kind.LATENCY, 75, service, "query " + describe(span), "database",
                            "The query \"" + span.attributes().get("db.statement") + "\" became slow, most likely because an index "
                                    + "is missing and it scans the whole table.", true, onset, evidence));
                } else if (external) {
                    findings.add(new Finding(Kind.LATENCY, 75, service, describe(span), "downstream-latency",
                            "The " + describe(span) + " called by " + endpoint + " became slow.", true, onset, evidence));
                } else {
                    findings.add(new Finding(Kind.LATENCY, 40, service, endpoint, "other",
                            endpoint + " became slow in code that has no span of its own.", false, onset, evidence));
                }
            }
        });
        return findings;
    }

    // ---------------------------------------------------------------- traces

    /**
     * In a sample of traces from the end of the window that contain a matching slow span, finds the span
     * below it (or the span itself) that most often has the largest self time.
     */
    private Span slowest(String service, String condition, long minMs, TimeWindow w, java.util.function.Predicate<Span> entry) {
        String traceql = "{ resource.service.name = \"" + service + "\" && " + condition + " && duration > " + minMs + "ms }";
        Map<String, List<Span>> votes = new HashMap<>();
        for (TraceSummary t : tempo.search(traceql, lateWindow(w), SAMPLE_TRACES)) {
            List<Span> spans = tempo.getTrace(t.traceId()).orElse(List.of());
            spans.stream().filter(entry).max(Comparator.comparingDouble(Span::durationMs)).ifPresent(root -> {
                Span culprit = largestSelfTime(root, spans);
                votes.computeIfAbsent(key(culprit), k -> new ArrayList<>()).add(culprit);
            });
        }
        return votes.values().stream().max(Comparator.comparingInt(List::size)).map(l -> l.get(0)).orElse(null);
    }

    private static Span largestSelfTime(Span root, List<Span> spans) {
        Span best = root;
        double bestSelf = -1;
        List<Span> open = new ArrayList<>(List.of(root));
        while (!open.isEmpty()) {
            Span span = open.remove(open.size() - 1);
            List<Span> children = spans.stream()
                    .filter(s -> span.spanId().equals(s.parentSpanId()) && !s.kind().equals("CONSUMER")).toList();
            double self = span.durationMs() - children.stream().mapToDouble(Span::durationMs).sum();
            if (self > bestSelf) {
                bestSelf = self;
                best = span;
            }
            open.addAll(children);
        }
        return best;
    }

    private static String key(Span s) {
        return s.service() + " " + s.name();
    }

    private static String describe(Span s) {
        return EXTERNAL_CALLS.getOrDefault(key(s), s.name());
    }

    /** First application frame of the innermost exception, e.g. {@code order.service.PricingService.quote(PricingService.java:53)}. */
    static Optional<String> appFrame(String stackTrace) {
        if (stackTrace == null) {
            return Optional.empty();
        }
        Matcher inner = APP_FRAME.matcher(stackTrace.substring(Math.max(0, stackTrace.lastIndexOf("Caused by:"))));
        Matcher any = APP_FRAME.matcher(stackTrace);
        Matcher found = inner.find() ? inner : any.find() ? any : null;
        return found == null ? Optional.empty() : Optional.of(found.group(1) + "(" + found.group(2) + ")");
    }

    // ---------------------------------------------------------------- changes and ranking

    private List<Change> changes(TimeWindow w) {
        return loki.query("{service_name=~\".+\"} | scope_name=\"deployments\" | keep service_name",
                new TimeWindow(w.start().minus(CHANGE_LOOKBACK), w.end()), 100).stream()
                .map(e -> new Change(e.timestamp(), e.service(), e.line())).toList();
    }

    private static ObjectNode report(String symptom, List<Finding> findings, List<Change> changes) {
        List<Finding> ranked = new ArrayList<>(findings);
        ranked.sort(Comparator.comparingInt((Finding f) -> score(f, symptom)).reversed());

        ObjectNode diagnosis = JsonMapper.shared().createObjectNode();
        ArrayNode causes = JsonMapper.shared().createArrayNode();
        for (Finding f : ranked.subList(0, Math.min(3, ranked.size()))) {
            Change change = changes.stream()
                    .filter(c -> f.onset() != null && c.service().equals(f.service())
                            && !c.time().isBefore(f.onset().minus(CHANGE_LOOKBACK)) && !c.time().isAfter(f.onset().plus(STEP)))
                    .max(Comparator.comparing(Change::time)).orElse(null);
            ObjectNode cause = causes.addObject();
            cause.put("rank", causes.size());
            cause.put("service", f.service());
            cause.put("component", f.component());
            cause.put("category", f.category());
            cause.put("cause", f.cause() + (change == null ? "" : " It started right after: " + change.text()));
            cause.put("confidence", f.located() && change != null ? "high" : f.located() || change != null ? "medium" : "low");
            ArrayNode evidence = cause.putArray("evidence");
            f.evidence().forEach(evidence::add);
            if (change != null) {
                evidence.add("Change at " + change.time() + ": " + change.text());
            }
        }
        diagnosis.put("summary", "Rule-based result. " + causes.get(0).path("cause").asString());
        diagnosis.set("root_causes", causes);
        diagnosis.putArray("recommended_actions").add("Check " + causes.get(0).path("component").asString()
                + " in " + causes.get(0).path("service").asString() + "; undo the change named above, if any.");
        return diagnosis;
    }

    private static int score(Finding f, String symptom) {
        return f.score() + (SYMPTOM_WORDS.get(f.kind()).matcher(symptom).find() ? SYMPTOM_BONUS : 0);
    }

    // ---------------------------------------------------------------- series helpers

    private List<Series> range(String promql, TimeWindow w) {
        return prometheus.queryRange(promql, w, STEP);
    }

    private static Map<String, Series> byLabel(List<Series> series) {
        Map<String, Series> m = new LinkedHashMap<>();
        series.forEach(s -> m.put(s.label("service_name"), s));
        return m;
    }

    private static TimeWindow earlyWindow(TimeWindow w) {
        return new TimeWindow(w.start(), w.start().plus(w.length().dividedBy(4)));
    }

    private static TimeWindow lateWindow(TimeWindow w) {
        return new TimeWindow(w.end().minus(w.length().dividedBy(4)), w.end());
    }

    private static double early(Series s, TimeWindow w) {
        return median(s, earlyWindow(w));
    }

    private static double late(Series s, TimeWindow w) {
        return median(s, lateWindow(w));
    }

    /** Median of the samples in {@code part}, NaN if there are none. Comparisons with NaN are false, so no rule fires. */
    private static double median(Series s, TimeWindow part) {
        double[] values = within(s, part).stream().mapToDouble(Sample::value).filter(v -> !Double.isNaN(v)).sorted().toArray();
        return values.length == 0 ? Double.NaN : values[values.length / 2];
    }

    private static double sum(Series s, TimeWindow part) {
        return within(s, part).stream().mapToDouble(Sample::value).sum();
    }

    private static List<Sample> within(Series s, TimeWindow part) {
        return s.samples().stream().filter(x -> !x.time().isBefore(part.start()) && !x.time().isAfter(part.end())).toList();
    }

    /** First time after the early quarter that a sample satisfies the condition. */
    private static Instant onset(Series s, TimeWindow w, DoublePredicate abnormal) {
        Instant from = earlyWindow(w).end();
        return s.samples().stream().filter(x -> x.time().isAfter(from) && abnormal.test(x.value()))
                .map(Sample::time).findFirst().orElse(null);
    }

    private static String selector(String service) {
        return "{service_name=\"" + service + "\"}";
    }
}
