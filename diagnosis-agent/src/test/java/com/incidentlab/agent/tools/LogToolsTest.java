package com.incidentlab.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import tools.jackson.databind.ObjectMapper;
import com.incidentlab.agent.observability.LokiClient;
import com.incidentlab.agent.observability.LokiClient.LogEntry;
import com.incidentlab.agent.observability.PrometheusClient.Sample;
import com.incidentlab.agent.observability.PrometheusClient.Series;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class LogToolsTest {

    private static final TimeWindow WINDOW = new TimeWindow(Instant.parse("2026-11-24T00:10:00Z"), Instant.parse("2026-11-24T00:20:00Z"));
    private final ObjectMapper mapper = new ObjectMapper();
    private final LokiClient loki = mock(LokiClient.class);

    private ToolInput input(String json) throws Exception {
        return new ToolInput(mapper.readTree(json), WINDOW);
    }

    private static LogEntry log(String time, String line, Map<String, String> fields) {
        return new LogEntry(Instant.parse(time), fields, line);
    }

    @Test
    void searchLogsGroupsByMagnitudeAndNeverFetchesStackTraces() throws Exception {
        when(loki.metricRange(any(), eq(WINDOW), any())).thenReturn(List.of(new Series(
                Map.of("service_name", "notification-service", "detected_level", "info"),
                List.of(new Sample(Instant.parse("2026-11-24T00:11:00Z"), 2), new Sample(Instant.parse("2026-11-24T00:12:00Z"), 1)))));
        Map<String, String> f = Map.of("service_name", "notification-service", "detected_level", "info",
                "scope_name", "com.incidentlab.notification.service.NotificationService", "trace_id", "t1");
        when(loki.query(any(), eq(WINDOW), anyInt())).thenReturn(List.of(
                log("2026-11-24T00:12:00Z", "Order confirmation sent for order 50319 in 1500 ms", f),
                log("2026-11-24T00:11:30Z", "Order confirmation sent for order 50318 in 1500 ms", f),
                log("2026-11-24T00:11:00Z", "Order confirmation sent for order 50317 in 20 ms", f)));

        String out = new SearchLogsTool(loki).execute(input("{\"service\":\"notification-service\",\"min_level\":\"info\",\"contains\":\"confirmation\"}"));

        assertThat(out).contains("3 records in total").contains("notification-service INFO: 3 records");
        assertThat(out).contains("Message groups (2,").contains("- 2x").contains("- 1x");
        assertThat(out).contains("c.i.n.s.NotificationService").contains("example trace_id=t1");
        ArgumentCaptor<String> logql = ArgumentCaptor.forClass(String.class);
        verify(loki).query(logql.capture(), eq(WINDOW), anyInt());
        assertThat(logql.getValue())
                .startsWith("{service_name=\"notification-service\"} | detected_level=~\"info|")
                .contains("|~ `(?i)\\Qconfirmation\\E`")
                .endsWith(SearchLogsTool.KEEP)
                .doesNotContain("exception_stacktrace");
    }

    @Test
    void searchLogsHidesTraceIdsOfChangeEvents() {
        LogEntry change = log("2026-11-24T00:10:01Z", "Change applied to order-service: Deployed 1.8.0",
                Map.of("service_name", "order-service", "scope_name", "deployments", "trace_id", "admin-trace"));
        assertThat(SearchLogsTool.visibleTraceId(change)).isNull();
    }

    @Test
    void containsFilterRecoversOriginalLine() {
        assertThat(LogQueries.originalLine("Unhandled error" + LogQueries.MARKER + "c.x.Handler java.lang.NPE msg"))
                .isEqualTo("Unhandled error");
        assertThat(LogQueries.contains("a`b\\Ec")).contains("\\Qabc\\E");
    }

    @Test
    void recentChangesLookBackThreeHoursAndDropTraceIds() throws Exception {
        when(loki.query(any(), any(), anyInt())).thenReturn(List.of(
                log("2026-11-24T00:05:00Z", "Change applied to order-service: Enabled feature flag x", Map.of("service_name", "order-service")),
                log("2026-11-23T22:00:00Z", "Change applied to inventory-service: Applied migration V12", Map.of("service_name", "inventory-service"))));

        String out = new RecentChangesTool(loki).execute(input("{}"));

        ArgumentCaptor<String> logql = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<TimeWindow> w = ArgumentCaptor.forClass(TimeWindow.class);
        verify(loki).query(logql.capture(), w.capture(), anyInt());
        assertThat(w.getValue().start()).isEqualTo(Instant.parse("2026-11-23T21:10:00Z"));
        assertThat(logql.getValue()).contains("scope_name=\"deployments\"").endsWith("| keep service_name");
        assertThat(out).contains("2 change events");
        assertThat(out.indexOf("V12")).isLessThan(out.indexOf("feature flag"));   // oldest first
    }

    @Test
    void stackTraceTrimKeepsHeadersAndApplicationFrames() {
        String stack = """
                java.lang.NullPointerException: promo is null
                \tat org.lib.A.a(A.java:1)
                \tat org.lib.B.b(B.java:2)
                \tat org.lib.C.c(C.java:3)
                \tat org.lib.D.d(D.java:4)
                \tat com.incidentlab.order.service.PricingService.percentOffV2(PricingService.java:73)
                \tat org.lib.E.e(E.java:5)
                Caused by: java.lang.IllegalStateException: inner
                \tat org.lib.F.f(F.java:6)
                \t... 12 more""";

        String out = StackTraceTool.trim(stack);

        assertThat(out).contains("NullPointerException: promo is null").contains("C.java:3")
                .contains("\t... 1 framework frames omitted\n\tat com.incidentlab.order.service.PricingService.percentOffV2(PricingService.java:73)")
                .contains("Caused by: java.lang.IllegalStateException: inner").contains("F.java:6")
                .doesNotContain("D.java:4").doesNotContain("E.java:5");
    }

    @Test
    void signatureKeepsNumberMagnitude() {
        assertThat(Format.signature("sent order 50319 in 1500 ms")).isEqualTo(Format.signature("sent order 49265 in 1234 ms"));
        assertThat(Format.signature("sent order 50319 in 1500 ms")).isNotEqualTo(Format.signature("sent order 50319 in 20 ms"));
    }
}
