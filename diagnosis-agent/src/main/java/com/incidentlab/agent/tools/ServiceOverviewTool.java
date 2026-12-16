package com.incidentlab.agent.tools;

import com.incidentlab.agent.observability.PrometheusClient;
import com.incidentlab.agent.observability.PrometheusClient.Series;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/**
 * One-call health summary: RED metrics per endpoint and per downstream dependency, DB pool usage
 * and broker-side Kafka lag, each sampled at a few points across the window so the onset shows.
 */
@Component
public class ServiceOverviewTool implements AgentTool {

    /** Lab plumbing (fault toggles, health checks, API docs) is not part of the system under test. */
    public static final String ROUTE_FILTER = "http_route!~\"/admin.*|/actuator.*|/v3/api-docs.*|/swagger-ui.*\"";
    static final int POINTS = 8;

    private final PrometheusClient prometheus;

    public ServiceOverviewTool(PrometheusClient prometheus) {
        this.prometheus = prometheus;
    }

    @Override
    public String name() {
        return "get_service_overview";
    }

    @Override
    public String description() {
        return "Health summary of every service, sampled at 8 points across the time range: per HTTP endpoint "
                + "the request rate, 5xx error percentage and p95 latency; per outgoing HTTP dependency the call "
                + "rate, error percentage and p95; database connection pool usage; and broker-side Kafka consumer "
                + "lag. Call this first to see which services deviate and when it started, and again with a "
                + "different start/end to compare against a healthy baseline.";
    }

    @Override
    public Map<String, Object> inputProperties() {
        return Schemas.props(
                "start", Schemas.string(Schemas.START_DESC),
                "end", Schemas.string(Schemas.END_DESC));
    }

    @Override
    public String execute(ToolInput input) {
        TimeWindow w = input.window();
        Duration step = Duration.ofSeconds(Math.max(15, w.length().toSeconds() / 40));
        String range = Math.max(60, step.toSeconds() * 2) + "s";
        Duration tolerance = step.multipliedBy(2);
        List<Instant> points = samplePoints(w);

        StringBuilder out = new StringBuilder();
        out.append("Time range ").append(Format.time(w.start())).append(" .. ").append(Format.time(w.end()))
                .append(" (UTC). Columns are samples at:\n  ")
                .append(String.join(" ", points.stream().map(p -> Format.padLeft(Format.hms(p).substring(0, 5), 7)).toList()))
                .append("\n");

        // --- inbound HTTP
        Function<Series, String> endpoint = s -> s.label("service_name") + " " + s.label("http_request_method") + " " + s.label("http_route");
        String by = "service_name, http_request_method, http_route";
        Map<String, Series> rate = byKey(q("sum by (" + by + ") (rate(http_server_request_duration_seconds_count{" + ROUTE_FILTER + "}[" + range + "]))", w, step), endpoint);
        Map<String, Series> errors = byKey(q("sum by (" + by + ") (rate(http_server_request_duration_seconds_count{" + ROUTE_FILTER + ",http_response_status_code=~\"5..\"}[" + range + "]))", w, step), endpoint);
        Map<String, Series> p95 = byKey(q("histogram_quantile(0.95, sum by (le, " + by + ") (rate(http_server_request_duration_seconds_bucket{" + ROUTE_FILTER + "}[" + range + "])))", w, step), endpoint);
        out.append("\nHTTP endpoints (server side):\n");
        appendRed(out, rate, errors, p95, points, tolerance, "5xx %");

        // --- outbound HTTP
        Function<Series, String> dependency = s -> s.label("service_name") + " -> " + s.label("server_address") + " " + s.label("http_request_method");
        String byDep = "service_name, server_address, http_request_method";
        Map<String, Series> crate = byKey(q("sum by (" + byDep + ") (rate(http_client_request_duration_seconds_count[" + range + "]))", w, step), dependency);
        Map<String, Series> cerr = byKey(q("sum by (" + byDep + ") (rate(http_client_request_duration_seconds_count{error_type!=\"\"}[" + range + "]))", w, step), dependency);
        Map<String, Series> cp95 = byKey(q("histogram_quantile(0.95, sum by (le, " + byDep + ") (rate(http_client_request_duration_seconds_bucket[" + range + "])))", w, step), dependency);
        out.append("\nOutgoing HTTP calls (client side; errors = failed calls incl. timeouts and 5xx):\n");
        appendRed(out, crate, cerr, cp95, points, tolerance, "error %");

        // --- DB pools
        Map<String, Series> used = byKey(q("max by (service_name) (db_client_connections_usage{state=\"used\"})", w, step), s -> s.label("service_name"));
        Map<String, Series> pending = byKey(q("max by (service_name) (db_client_connections_pending_requests)", w, step), s -> s.label("service_name"));
        Map<String, Series> max = byKey(q("max by (service_name) (db_client_connections_max)", w, step), s -> s.label("service_name"));
        out.append("\nDatabase connection pools:\n");
        if (used.isEmpty()) {
            out.append("  (no pool metrics in this range)\n");
        }
        for (String svc : used.keySet()) {
            double cap = max.containsKey(svc) ? lastValue(max.get(svc)) : Double.NaN;
            out.append("  ").append(svc).append(" (max ").append(Format.num(cap)).append(" connections)\n");
            out.append(row("used", used.get(svc), points, tolerance, v -> v));
            if (pending.containsKey(svc)) {
                out.append(row("waiting", pending.get(svc), points, tolerance, v -> v));
            }
        }

        // --- Kafka
        Map<String, Series> lag = byKey(q("sum by (consumergroup, topic) (kafka_consumergroup_lag)", w, step),
                s -> "group " + s.label("consumergroup") + ", topic " + s.label("topic"));
        out.append("\nKafka consumer lag (broker-side, messages not yet processed):\n");
        if (lag.isEmpty()) {
            out.append("  (no lag metrics in this range)\n");
        }
        lag.forEach((k, s) -> out.append("  ").append(k).append("\n").append(row("lag", s, points, tolerance, v -> v)));

        out.append("\n'-' = no data at that point. Use query_metrics for other metrics or finer resolution.\n");
        return out.toString();
    }

    private void appendRed(StringBuilder out, Map<String, Series> rate, Map<String, Series> errors,
                           Map<String, Series> p95, List<Instant> points, Duration tolerance, String errorLabel) {
        if (rate.isEmpty()) {
            out.append("  (no traffic in this range)\n");
            return;
        }
        for (String key : rate.keySet()) {
            Series r = rate.get(key);
            Series e = errors.get(key);
            out.append("  ").append(key).append("\n");
            out.append(row("req/s", r, points, tolerance, v -> v));
            StringBuilder errRow = new StringBuilder("    " + Format.pad(errorLabel, 8));
            for (Instant p : points) {
                double total = r.valueAt(p, tolerance);
                double bad = e == null ? 0 : e.valueAt(p, tolerance);
                if (Double.isNaN(bad) && !Double.isNaN(total)) {
                    bad = 0;
                }
                double pct = Double.isNaN(total) || total <= 0 ? Double.NaN : 100 * bad / total;
                errRow.append(Format.padLeft(Format.num(pct), 7));
            }
            out.append(errRow).append("\n");
            if (p95.containsKey(key)) {
                out.append(row("p95 ms", p95.get(key), points, tolerance, v -> v * 1000));
            }
        }
    }

    private static String row(String label, Series s, List<Instant> points, Duration tolerance,
                              java.util.function.DoubleUnaryOperator transform) {
        StringBuilder sb = new StringBuilder("    " + Format.pad(label, 8));
        for (Instant p : points) {
            sb.append(Format.padLeft(Format.num(transform.applyAsDouble(s.valueAt(p, tolerance))), 7));
        }
        return sb.append("\n").toString();
    }

    private List<Series> q(String promql, TimeWindow w, Duration step) {
        return prometheus.queryRange(promql, w, step);
    }

    private static Map<String, Series> byKey(List<Series> series, Function<Series, String> key) {
        Map<String, Series> m = new TreeMap<>();
        series.stream().sorted(Comparator.comparing(key)).forEach(s -> m.putIfAbsent(key.apply(s), s));
        return m;
    }

    private static double lastValue(Series s) {
        return s.samples().isEmpty() ? Double.NaN : s.samples().get(s.samples().size() - 1).value();
    }

    static List<Instant> samplePoints(TimeWindow w) {
        List<Instant> points = new ArrayList<>();
        long span = w.length().toMillis();
        for (int i = 0; i < POINTS; i++) {
            points.add(w.start().plusMillis(span * i / (POINTS - 1)));
        }
        return points;
    }
}
