package com.incidentlab.agent.tools;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import tools.jackson.databind.ObjectMapper;
import com.incidentlab.agent.observability.TempoClient;
import com.incidentlab.agent.observability.TempoClient.Span;
import com.incidentlab.agent.observability.TempoClient.TraceSummary;
import com.incidentlab.agent.observability.TimeWindow;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class TraceToolsTest {

    private static final TimeWindow WINDOW = new TimeWindow(Instant.parse("2026-11-24T00:10:00Z"), Instant.parse("2026-11-24T00:20:00Z"));
    private final ObjectMapper mapper = new ObjectMapper();
    private final TempoClient tempo = mock(TempoClient.class);

    private ToolInput input(String json) throws Exception {
        return new ToolInput(mapper.readTree(json), WINDOW);
    }

    private static Span span(String id, String parent, String service, String name, long startMs, long endMs,
                             Map<String, String> attrs) {
        return new Span(id, parent, service, name, "SERVER", startMs * 1_000_000, endMs * 1_000_000, false, "", attrs, List.of());
    }

    @Test
    void searchHidesAdminTracesAndSortsSlowestFirst() throws Exception {
        when(tempo.search(eq("{ resource.service.name = \"order-service\" && duration >= 1000ms }"), eq(WINDOW), anyInt()))
                .thenReturn(List.of(
                        new TraceSummary("aaa1", "order-service", "POST /orders", WINDOW.start(), 1200),
                        new TraceSummary("bbb2", "inventory-service", "POST /admin/faults/{id}/enable", WINDOW.start(), 9000),
                        new TraceSummary("ccc3", "order-service", "POST /orders", WINDOW.start(), 3500)));

        String out = new SearchTracesTool(tempo).execute(input("{\"service\":\"order-service\",\"min_duration_ms\":1000}"));

        assertThat(out).contains("2 traces matched").doesNotContain("admin").doesNotContain("bbb2");
        assertThat(out.indexOf("ccc3")).isLessThan(out.indexOf("aaa1"));
    }

    /** Like Tempo: applies the trace-duration filter, then returns the first {@code limit} matches, unsorted. */
    private void tempoHolds(List<TraceSummary> traces) {
        Pattern floor = Pattern.compile("traceDuration >= (\\d+)ms");
        when(tempo.search(any(), eq(WINDOW), anyInt())).thenAnswer(call -> {
            String traceql = call.getArgument(0);
            int limit = call.getArgument(2);
            Matcher m = floor.matcher(traceql);
            long min = m.find() ? Long.parseLong(m.group(1)) : 0;
            return traces.stream().filter(t -> t.durationMs() >= min).limit(limit).toList();
        });
    }

    private static TraceSummary order(int i, long durationMs) {
        return new TraceSummary("id" + i, "order-service", "POST /orders", WINDOW.start().plusMillis(i * 200L), durationMs);
    }

    private static List<String> traceIds(String out) {
        return out.lines().filter(l -> l.startsWith("- ")).map(l -> l.split(" ")[1]).toList();
    }

    @Test
    void searchFindsSlowestTracesBeyondTheFirstBatch() throws Exception {
        // 2,000 ordinary requests of 30-59 ms, then three slow ones that a single limited query never reaches
        List<TraceSummary> traces = new ArrayList<>(IntStream.range(0, 2000).mapToObj(i -> order(i, 30 + i % 30)).toList());
        traces.add(order(2000, 3500));
        traces.add(order(2001, 3700));
        traces.add(order(2002, 3600));
        tempoHolds(traces);

        String out = new SearchTracesTool(tempo).execute(input("{\"limit\":3}"));

        assertThat(out).startsWith("At least ").contains("traces matched { } between").contains("; slowest 3:");
        assertThat(traceIds(out)).containsExactly("id2001", "id2002", "id2000");
    }

    @Test
    void searchSaysWhenResultsAreOnlyASample() throws Exception {
        tempoHolds(IntStream.range(0, 500).mapToObj(i -> order(i, 40)).toList());   // duration cannot separate them

        String out = new SearchTracesTool(tempo).execute(input("{\"limit\":5}"));

        assertThat(out).startsWith("At least 100 traces matched").contains("5 of them (a sample").doesNotContain("slowest");
        assertThat(traceIds(out)).hasSize(5);
    }

    @Test
    void getTraceReportsAdminTracesAsNotFound() throws Exception {
        when(tempo.getTrace("abc")).thenReturn(Optional.of(List.of(
                span("1", null, "inventory-service", "POST /admin/faults/{id}/enable", 0, 5,
                        Map.of("url.path", "/admin/faults/missing-index/enable")))));

        String out = new GetTraceTool(tempo).execute(input("{\"trace_id\":\"abc\"}"));

        assertThat(out).isEqualTo(String.format(GetTraceTool.NOT_FOUND, "abc"));
        assertThat(out).doesNotContain("missing-index");
    }

    @Test
    void getTraceShowsTreeAndSelfTime() throws Exception {
        when(tempo.getTrace("abc")).thenReturn(Optional.of(List.of(
                span("1", null, "order-service", "POST /orders", 0, 2010, Map.of("http.response.status_code", "503")),
                span("2", "1", "inventory-service", "POST /inventory/reserve", 5, 3510, Map.of()),
                span("3", "2", "inventory-service", "SELECT inventory.stock_movement", 6, 8,
                        Map.of("db.statement", "select count(*) from stock_movement where sku=?")))));

        String out = new GetTraceTool(tempo).execute(input("{\"trace_id\":\"abc\"}"));

        assertThat(out).contains("3 spans").contains("services: order-service, inventory-service");
        assertThat(out).contains("+0ms 2010ms order-service SERVER POST /orders http.response.status_code=503");
        assertThat(out).contains("  +5ms 3505ms inventory-service SERVER POST /inventory/reserve self=3503ms");
        assertThat(out).contains("    +6ms 2ms inventory-service SERVER SELECT inventory.stock_movement db.statement=select count(*)");
    }

    @Test
    void selfTimeHandlesOverlappingChildren() {
        Span parent = span("1", null, "s", "p", 0, 100, Map.of());
        List<Span> kids = List.of(span("2", "1", "s", "a", 10, 40, Map.of()), span("3", "1", "s", "b", 30, 60, Map.of()));
        assertThat(GetTraceTool.selfTimeMs(parent, kids)).isEqualTo(50.0);
    }

    @Test
    void searchWithoutFiltersUsesEmptySpanset() throws Exception {
        assertThat(SearchTracesTool.traceQl(input("{}"))).isEqualTo("{ }");
        assertThat(SearchTracesTool.traceQl(input("{\"span_name\":\"say \\\"hi\\\"\",\"errors_only\":true}")))
                .isEqualTo("{ name = \"say \\\"hi\\\"\" && status = error }");
        when(tempo.search(any(), any(), anyInt())).thenReturn(List.of());
        assertThat(new SearchTracesTool(tempo).execute(input("{}"))).startsWith("0 traces matched");
    }
}
