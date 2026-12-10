package com.incidentlab.agent.observability;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import org.junit.jupiter.api.Test;

class TimeWindowTest {

    @Test
    void parsesShortDurations() {
        assertThat(TimeWindow.parseDuration("15m")).isEqualTo(Duration.ofMinutes(15));
        assertThat(TimeWindow.parseDuration("2h")).isEqualTo(Duration.ofHours(2));
        assertThat(TimeWindow.parseDuration("1h30m")).isEqualTo(Duration.ofMinutes(90));
        assertThatThrownBy(() -> TimeWindow.parseDuration("15 minutes")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TimeWindow.parseDuration("0m")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void parsesUtcAndOffsetInstants() {
        assertThat(TimeWindow.parseInstant("2026-11-24T00:10:00Z")).isEqualTo(Instant.parse("2026-11-24T00:10:00Z"));
        assertThat(TimeWindow.parseInstant("2026-11-24T08:10:00+08:00")).isEqualTo(Instant.parse("2026-11-24T00:10:00Z"));
        assertThatThrownBy(() -> TimeWindow.parseInstant("yesterday")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lokiNanosKeepSubSecondPrecision() {
        TimeWindow w = new TimeWindow(Instant.ofEpochSecond(1795479072, 693_000_000), Instant.ofEpochSecond(1795479972));
        assertThat(w.startNanos()).isEqualTo("1795479072693000000");
        assertThat(w.endNanos()).isEqualTo("1795479972000000000");
    }

    @Test
    void rejectsEmptyOrInvertedRanges() {
        Instant t = Instant.parse("2026-11-24T00:10:00Z");
        assertThatThrownBy(() -> new TimeWindow(t, t)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new TimeWindow(t, t.minusSeconds(1))).isInstanceOf(IllegalArgumentException.class);
    }
}
