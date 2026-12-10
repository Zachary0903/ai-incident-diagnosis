package com.incidentlab.agent.tools;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Compact, unit-labelled text formatting for tool results. */
final class Format {

    private static final DateTimeFormatter HMS = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneOffset.UTC);
    private static final Pattern UUID = Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    private static final Pattern HEX_ID = Pattern.compile("\\b(?=[0-9a-fA-F]*\\d)[0-9a-fA-F]{8,}\\b");
    private static final Pattern NUMBER = Pattern.compile("\\d+");

    private Format() {
    }

    /** Full UTC timestamp to the second, e.g. {@code 2026-11-24T00:10:53Z}. */
    static String time(Instant t) {
        return t.truncatedTo(ChronoUnit.SECONDS).toString();
    }

    /** Time of day only, e.g. {@code 00:10:53}; used inside series where the date is in the header. */
    static String hms(Instant t) {
        return HMS.format(t);
    }

    /** Up to 3 significant figures; {@code -} for NaN. */
    static String num(double v) {
        if (Double.isNaN(v)) {
            return "-";
        }
        if (Double.isInfinite(v)) {
            return v > 0 ? "+Inf" : "-Inf";
        }
        double a = Math.abs(v);
        String s;
        if (a == 0) {
            return "0";
        } else if (a >= 100) {
            s = String.format(Locale.ROOT, "%.0f", v);
        } else if (a >= 10) {
            s = String.format(Locale.ROOT, "%.1f", v);
        } else if (a >= 1) {
            s = String.format(Locale.ROOT, "%.2f", v);
        } else {
            s = String.format(Locale.ROOT, "%.3f", v);
        }
        if (s.contains(".")) {
            s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        }
        return s;
    }

    static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        String oneLine = s.replace("\r", "").replace("\n", " ⏎ ").strip();
        return oneLine.length() <= max ? oneLine : oneLine.substring(0, max - 1) + "…";
    }

    /** {@code com.incidentlab.order.exception.GlobalExceptionHandler} -> {@code c.i.o.e.GlobalExceptionHandler}. */
    static String logger(String name) {
        if (name == null) {
            return "-";
        }
        String[] parts = name.split("\\.");
        if (parts.length <= 1) {
            return name;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            sb.append(parts[i].isEmpty() ? "" : parts[i].charAt(0)).append('.');
        }
        return sb.append(parts[parts.length - 1]).toString();
    }

    /**
     * Replaces ids and numbers so log messages that differ only in values group together.
     * A number keeps its digit count ({@code 1500} -> {@code #4}), so "sent in 20 ms" and
     * "sent in 1500 ms" stay in separate groups while ids of the same length still merge.
     */
    static String signature(String s) {
        if (s == null) {
            return "";
        }
        String out = UUID.matcher(s).replaceAll("<uuid>");
        out = HEX_ID.matcher(out).replaceAll("<id>");
        return NUMBER.matcher(out).replaceAll(m -> "#" + m.group().length());
    }

    static String labels(Map<String, String> labels) {
        return labels.entrySet().stream()
                .map(e -> e.getKey() + "=\"" + e.getValue() + "\"")
                .collect(Collectors.joining(", ", "{", "}"));
    }

    static String pad(String s, int width) {
        return s.length() >= width ? s : s + " ".repeat(width - s.length());
    }

    static String padLeft(String s, int width) {
        return s.length() >= width ? s : " ".repeat(width - s.length()) + s;
    }
}
