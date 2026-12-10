package com.incidentlab.agent.observability;

import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** A closed time range [start, end] in UTC, as used by every backend query. */
public record TimeWindow(Instant start, Instant end) {

    private static final Pattern DURATION = Pattern.compile("(\\d+)\\s*([smhd])");

    public TimeWindow {
        Objects.requireNonNull(start, "start");
        Objects.requireNonNull(end, "end");
        if (!start.isBefore(end)) {
            throw new IllegalArgumentException("start must be before end (got " + start + " .. " + end + ")");
        }
    }

    public static TimeWindow ending(Instant end, Duration length) {
        return new TimeWindow(end.minus(length), end);
    }

    public Duration length() {
        return Duration.between(start, end);
    }

    /** Loki expects nanosecond epoch timestamps. */
    public String startNanos() {
        return nanos(start);
    }

    public String endNanos() {
        return nanos(end);
    }

    @Override
    public String toString() {
        return start + " .. " + end;
    }

    private static String nanos(Instant t) {
        return Long.toString(t.getEpochSecond()) + String.format("%09d", t.getNano());
    }

    /** Parses ISO-8601 instants such as {@code 2026-11-24T00:10:00Z} or {@code 2026-11-24T08:10:00+08:00}. */
    public static Instant parseInstant(String text) {
        String s = text.trim();
        try {
            return Instant.parse(s);
        } catch (DateTimeParseException e) {
            try {
                return OffsetDateTime.parse(s).toInstant();
            } catch (DateTimeParseException e2) {
                throw new IllegalArgumentException(
                        "'" + text + "' is not an ISO-8601 UTC timestamp like 2026-11-24T00:10:00Z");
            }
        }
    }

    /** Parses short durations such as {@code 90s}, {@code 15m}, {@code 2h}, {@code 1d}, or {@code 1h30m}. */
    public static Duration parseDuration(String text) {
        Matcher m = DURATION.matcher(text.trim().toLowerCase());
        Duration total = Duration.ZERO;
        int consumed = 0;
        while (m.find()) {
            if (m.start() != consumed) {
                break;
            }
            long n = Long.parseLong(m.group(1));
            total = total.plus(switch (m.group(2)) {
                case "s" -> Duration.ofSeconds(n);
                case "m" -> Duration.ofMinutes(n);
                case "h" -> Duration.ofHours(n);
                default -> Duration.ofDays(n);
            });
            consumed = m.end();
        }
        if (consumed == 0 || consumed != text.trim().length() || total.isZero()) {
            throw new IllegalArgumentException("'" + text + "' is not a duration like 15m, 2h or 90s");
        }
        return total;
    }
}
