package today.bonfire.oss.bth4j.common;

import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import today.bonfire.oss.bth4j.exceptions.TaskValidationException;

/**
 * 5-field unix cron expressions. Fire times are the wall-clock times of a zone that match the expression. Where
 * the zone's clocks are set forward, the matches in the skipped stretch fire once together, at the moment of the
 * change. Where they are set back, an expression whose minute or hour field starts with {@code *} fires in both
 * passes of the repeated stretch and keeps its rhythm, and every other expression fires in the first pass only.
 */
public final class Cron {

    private static final int MAX_CACHED = 256;
    private static final int MAX_SEARCH_YEARS = 40;
    private static final Map<String, Integer> MONTH_NAMES = Map.ofEntries(
            Map.entry("JAN", 1),
            Map.entry("FEB", 2),
            Map.entry("MAR", 3),
            Map.entry("APR", 4),
            Map.entry("MAY", 5),
            Map.entry("JUN", 6),
            Map.entry("JUL", 7),
            Map.entry("AUG", 8),
            Map.entry("SEP", 9),
            Map.entry("OCT", 10),
            Map.entry("NOV", 11),
            Map.entry("DEC", 12));
    private static final Map<String, Integer> DOW_NAMES = Map.of(
            "SUN", 0,
            "MON", 1,
            "TUE", 2,
            "WED", 3,
            "THU", 4,
            "FRI", 5,
            "SAT", 6);

    /** The most recently used parsed expressions; synchronized, an access-ordered map changes on every read. */
    private static final Map<String, Parsed> PARSED = Collections.synchronizedMap(new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Parsed> eldest) {
            return size() > MAX_CACHED;
        }
    });

    /**
     * @param minutes            bits 0..59
     * @param hours              bits 0..23
     * @param daysOfMonth        bits 1..31
     * @param months             bits 1..12
     * @param daysOfWeek         bits 0..6 (0 = Sunday)
     * @param bothDaysRestricted both day-of-month and day-of-week are restricted (neither is {@code *})
     * @param everyMinuteOrHour  the minute or the hour field starts with a wildcard
     */
    private record Parsed(
            long minutes,
            int hours,
            int daysOfMonth,
            int months,
            int daysOfWeek,
            boolean bothDaysRestricted,
            boolean everyMinuteOrHour) {

        private boolean dayMatches(int year, int month, int day) {
            boolean domHit = (daysOfMonth & (1 << day)) != 0;
            int dow = LocalDate.of(year, month, day).getDayOfWeek().getValue() % 7;
            boolean dowHit = (daysOfWeek & (1 << dow)) != 0;
            return bothDaysRestricted ? (domHit || dowHit) : (domHit && dowHit);
        }

        /** The next wall-clock minute strictly after {@code local} that matches, whatever the zone. */
        Optional<LocalDateTime> nextMatch(LocalDateTime local) {
            var cand = local.truncatedTo(ChronoUnit.MINUTES).plusMinutes(1);
            int maxYear = cand.getYear() + MAX_SEARCH_YEARS;
            int year = cand.getYear();
            int month = cand.getMonthValue();
            int day = cand.getDayOfMonth();
            int hour = cand.getHour();
            int minute = cand.getMinute();

            while (year <= maxYear) {
                if ((months & (1 << month)) == 0) {
                    month++;
                    if (month > 12) {
                        month = 1;
                        year++;
                    }
                    day = 1;
                    hour = 0;
                    minute = 0;
                    continue;
                }

                int dim = YearMonth.of(year, month).lengthOfMonth();
                if (day > dim) {
                    month++;
                    if (month > 12) {
                        month = 1;
                        year++;
                    }
                    day = 1;
                    hour = 0;
                    minute = 0;
                    continue;
                }

                if (!dayMatches(year, month, day)) {
                    day++;
                    hour = 0;
                    minute = 0;
                    continue;
                }

                if ((hours & (1 << hour)) == 0) {
                    int nextHour = nextBit(hours, hour + 1, 23);
                    if (nextHour < 0) {
                        day++;
                        hour = 0;
                        minute = 0;
                    } else {
                        hour = nextHour;
                        minute = 0;
                    }
                    continue;
                }

                if ((minutes & (1L << minute)) == 0) {
                    int nextMin = nextBit(minutes, minute + 1, 59);
                    if (nextMin < 0) {
                        hour++;
                        minute = 0;
                        if (hour > 23) {
                            day++;
                            hour = 0;
                        }
                    } else {
                        minute = nextMin;
                    }
                    continue;
                }

                return Optional.of(LocalDateTime.of(year, month, day, hour, minute));
            }
            return Optional.empty();
        }
    }

    private Cron() {}

    /** @throws TaskValidationException when the expression does not parse */
    public static void validate(String expression) {
        parse(expression);
    }

    /** {@link #next(String, Instant, ZoneId)} in UTC. */
    public static Optional<Instant> next(String expression, Instant after) {
        return next(expression, after, ZoneOffset.UTC);
    }

    /**
     * @return the next fire time strictly after {@code after}, or empty when the expression never fires again
     * @throws TaskValidationException when the expression does not parse
     */
    public static Optional<Instant> next(String expression, Instant after, ZoneId zone) {
        var parsed = getOrParse(expression);
        var rules = (zone == null ? ZoneOffset.UTC : zone).getRules();
        // the expression is matched against wall-clock times only and the zone's rules place each match: the
        // stretch of one offset is searched up to the next change of the offset, then the stretch behind it
        var offset = rules.getOffset(after);
        var change = rules.nextTransition(after);
        var match = parsed.nextMatch(LocalDateTime.ofInstant(after, offset));
        while (match.isPresent()) {
            var local = match.get();
            if (change != null && !local.isBefore(change.getDateTimeBefore())) {
                if (change.isGap() && local.isBefore(change.getDateTimeAfter())) {
                    return Optional.of(change.getInstant());
                }
                offset = change.getOffsetAfter();
                if (change.isOverlap() && parsed.everyMinuteOrHour()) {
                    match = parsed.nextMatch(change.getDateTimeAfter().minusNanos(1));
                }
                change = rules.nextTransition(change.getInstant());
                continue;
            }
            var repeated = parsed.everyMinuteOrHour() ? null : secondPass(rules, local, offset);
            if (repeated == null) return Optional.of(local.toInstant(offset));
            match = parsed.nextMatch(repeated.getDateTimeBefore().minusNanos(1));
        }
        return Optional.empty();
    }

    /** The change that set the clocks back to {@code local} at {@code offset}, or null when it is not a repeat. */
    private static ZoneOffsetTransition secondPass(ZoneRules rules, LocalDateTime local, ZoneOffset offset) {
        var change = rules.getTransition(local);
        return change != null && change.isOverlap() && change.getOffsetAfter().equals(offset) ? change : null;
    }

    /** The parsed expressions currently cached; for tests. */
    static int cached() {
        return PARSED.size();
    }

    private static Parsed getOrParse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw invalidCron(expression, "blank expression");
        }
        var norm = normalize(expression);
        var cached = PARSED.get(norm);
        if (cached != null) return cached;
        var parsed = parseNormalized(norm, expression);
        PARSED.put(norm, parsed);
        return parsed;
    }

    private static Parsed parse(String expression) {
        if (expression == null || expression.isBlank()) {
            throw invalidCron(expression, "blank expression");
        }
        return parseNormalized(normalize(expression), expression);
    }

    private static Parsed parseNormalized(String normalized, String raw) {
        var fields = normalized.split(" ");
        if (fields.length != 5) {
            throw invalidCron(raw, "expected 5 fields, got " + fields.length);
        }
        long minutes = parseField(fields[0], 0, 59, null, false, raw, "minute");
        int hours = (int) parseField(fields[1], 0, 23, null, false, raw, "hour");
        int daysOfMonth = (int) parseField(fields[2], 1, 31, null, false, raw, "day of month");
        int months = (int) parseField(fields[3], 1, 12, MONTH_NAMES, false, raw, "month");
        int daysOfWeek = (int) parseField(fields[4], 0, 7, DOW_NAMES, true, raw, "day of week");
        return new Parsed(
                minutes,
                hours,
                daysOfMonth,
                months,
                daysOfWeek,
                !fields[2].equals("*") && !fields[4].equals("*"),
                fields[0].startsWith("*") || fields[1].startsWith("*"));
    }

    private static long parseField(
            String spec,
            int minVal,
            int maxVal,
            Map<String, Integer> names,
            boolean isDow,
            String raw,
            String fieldName) {
        try {
            return parseFieldSpec(spec, minVal, maxVal, names, isDow);
        } catch (IllegalArgumentException e) {
            throw invalidCron(raw, fieldName + ": " + e.getMessage());
        }
    }

    private static long parseFieldSpec(String spec, int minVal, int maxVal, Map<String, Integer> names, boolean isDow) {
        if (spec.isEmpty()) {
            throw new IllegalArgumentException("empty field");
        }
        long bits = 0;
        for (var part : spec.split(",", -1)) {
            if (part.isEmpty()) {
                throw new IllegalArgumentException("empty list element");
            }
            String rangeStr = part;
            int step = 1;
            boolean hasStep = false;
            int slash = part.indexOf('/');
            if (slash >= 0) {
                var after = part.substring(slash + 1);
                if (after.indexOf('/') >= 0) {
                    throw new IllegalArgumentException("multiple '/' in " + part);
                }
                rangeStr = part.substring(0, slash);
                step = parseUnsignedInt(after);
                if (step <= 0) {
                    throw new IllegalArgumentException("invalid step in " + part);
                }
                hasStep = true;
            }

            int start;
            int end;
            int dash;
            if (rangeStr.equals("*")) {
                start = minVal;
                // Avoid double-wrapping 7 as 0 when stepping over '*'.
                end = isDow ? 6 : maxVal;
            } else if ((dash = rangeStr.indexOf('-')) >= 0) {
                if (rangeStr.indexOf('-', dash + 1) >= 0) {
                    throw new IllegalArgumentException("multiple '-' in " + part);
                }
                start = parseAtom(rangeStr.substring(0, dash), minVal, maxVal, names);
                end = parseAtom(rangeStr.substring(dash + 1), minVal, maxVal, names);
                if (isDow && end == 0 && start >= 1 && start <= 6) {
                    end = 7;
                }
                if (start > end) {
                    throw new IllegalArgumentException("range start " + start + " exceeds end " + end);
                }
            } else {
                int v = parseAtom(rangeStr, minVal, maxVal, names);
                if (hasStep) {
                    if (isDow && v == 7) {
                        start = 0;
                        end = 6;
                    } else {
                        start = v;
                        end = isDow ? 6 : maxVal;
                    }
                } else {
                    start = v;
                    end = v;
                }
            }

            for (long v = start; v <= end; v += step) {
                int bit = isDow && v == 7 ? 0 : (int) v;
                bits |= 1L << bit;
            }
        }
        if (bits == 0) {
            throw new IllegalArgumentException("field matches no values");
        }
        return bits;
    }

    private static int parseAtom(String s, int minVal, int maxVal, Map<String, Integer> names) {
        if (s.isEmpty()) {
            throw new IllegalArgumentException("empty value");
        }
        if (names != null) {
            var named = names.get(s.toUpperCase(Locale.ROOT));
            if (named != null) {
                return named;
            }
        }
        int v = parseUnsignedInt(s);
        if (v < 0) {
            throw new IllegalArgumentException("invalid value " + s);
        }
        if (v < minVal || v > maxVal) {
            throw new IllegalArgumentException("value " + v + " out of range [" + minVal + ", " + maxVal + "]");
        }
        return v;
    }

    private static int parseUnsignedInt(String s) {
        if (s.isEmpty()) return -1;
        long n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return -1;
            n = n * 10 + (c - '0');
            if (n > Integer.MAX_VALUE) return -1;
        }
        return (int) n;
    }

    private static int nextBit(int mask, int from, int max) {
        for (int i = from; i <= max; i++) {
            if ((mask & (1 << i)) != 0) return i;
        }
        return -1;
    }

    private static int nextBit(long mask, int from, int max) {
        for (int i = from; i <= max; i++) {
            if ((mask & (1L << i)) != 0) return i;
        }
        return -1;
    }

    private static TaskValidationException invalidCron(String expression, String detail) {
        return new TaskValidationException(
                "invalid cron expression (5 field unix format expected): " + expression + ": " + detail);
    }

    /** Spaces around and between the fields do not make another expression. */
    private static String normalize(String expression) {
        return expression.strip().replaceAll("\\s+", " ");
    }

    /** @throws TaskValidationException when the zone id is unknown */
    public static ZoneId zone(String id) {
        if (id == null) return ZoneOffset.UTC;
        try {
            return ZoneId.of(id);
        } catch (RuntimeException e) {
            throw new TaskValidationException("unknown time zone " + id);
        }
    }
}
