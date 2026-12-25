package com.pixplaze.util;

import java.time.Duration;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/// Parses a duration string from configuration into a Duration: a number with a unit ("30s",
/// "5 minutes"; common aliases like sec, minute, hours, days are accepted) or a compound value
/// whose parts are summed ("1m30s"). Also provides max/min helpers for clamping.
public final class Durations {

    private static final Pattern PATTERN = Pattern.compile("(-?\\d+)\\s*([a-zA-Z]+)\\s*$");

    public static Duration parse(String value) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Invalid duration: " + value);
        }

        return parse(value, value);
    }

    private static Duration parse(String value, String initial) {
        Matcher matcher = PATTERN.matcher(value.trim());

        if (!matcher.find()) {
            throw new IllegalArgumentException("Invalid duration: '" + initial + "'");
        }

        long amount = Long.parseLong(matcher.group(1));
        String unit = matcher.group(2).toLowerCase(Locale.ROOT);
        String prefix = value.trim().substring(0, matcher.start()).trim();

        Duration current = switch (unit) {
            case "ns", "nano", "nanos", "nanosecond", "nanoseconds" ->
                    Duration.ofNanos(amount);
            case "us", "micro", "micros", "microsecond", "microseconds" ->
                    Duration.ofNanos(Math.multiplyExact(amount, 1_000L));
            case "ms", "milli", "millis", "millisecond", "milliseconds" ->
                    Duration.ofMillis(amount);
            case "s", "sec", "secs", "second", "seconds" ->
                    Duration.ofSeconds(amount);
            case "m", "min", "mins", "minute", "minutes" ->
                    Duration.ofMinutes(amount);
            case "h", "hr", "hrs", "hour", "hours" ->
                    Duration.ofHours(amount);
            case "d", "day", "days" ->
                    Duration.ofDays(amount);
            default -> throw new IllegalArgumentException("Unknown unit: '" + unit + "' in duration '" + initial + "'");
        };

        return prefix.isEmpty() ? current : current.plus(parse(prefix, initial));
    }

    public static Duration max(Duration first, Duration second) {
        if (first.compareTo(second) < 0) return second;
        else return first;
    }

    public static Duration min(Duration first, Duration second) {
        if (first.compareTo(second) > 0) return second;
        else return first;
    }
}
