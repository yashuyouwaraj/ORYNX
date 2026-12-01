package com.orynx.orchestrator.schedule;

import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Deterministic cron and IANA timezone / DST calculator built on Spring's {@link CronExpression}.
 *
 * <p>Supported cron formats:
 * <ul>
 *   <li>6-field Spring cron: {@code second minute hour day-of-month month day-of-week}</li>
 *   <li>5-field standard Unix cron: {@code minute hour day-of-month month day-of-week} (normalized by prepending {@code 0 })</li>
 * </ul>
 * Supports standard lists, ranges, steps ({@code *}/5), {@code L}, {@code W}, {@code #}, and named months/weekdays.
 * Rejects fixed numeric offsets unless they are canonical IANA zone IDs present in {@link ZoneId#getAvailableZoneIds()}.
 */
@Component
public class CronScheduleCalculator {

    private static final Set<String> AVAILABLE_ZONES = ZoneId.getAvailableZoneIds();

    public String normalizeAndValidateCron(String rawExpression) {
        if (rawExpression == null || rawExpression.isBlank()) {
            throw new IllegalArgumentException("cronExpression must not be blank");
        }
        String trimmed = rawExpression.trim().replaceAll("\\s+", " ");
        if (trimmed.length() > 128) {
            throw new IllegalArgumentException("cronExpression must not exceed 128 characters");
        }
        String[] parts = trimmed.split(" ");
        String normalized;
        if (parts.length == 5) {
            normalized = "0 " + trimmed;
        } else if (parts.length == 6) {
            normalized = trimmed;
        } else {
            throw new IllegalArgumentException(
                    "cronExpression must have 5 fields (min hour dom mon dow) or 6 fields (sec min hour dom mon dow), got " + parts.length
            );
        }
        if (normalized.length() > 128) {
            throw new IllegalArgumentException("Normalized cronExpression must not exceed 128 characters");
        }
        try {
            CronExpression parsed = CronExpression.parse(normalized);
            if (parsed.next(ZonedDateTime.now(ZoneId.of("UTC"))) == null) {
                throw new IllegalArgumentException("Cron expression '" + rawExpression + "' produces no future fire times");
            }
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("Invalid cronExpression '" + rawExpression + "': " + ex.getMessage(), ex);
        }
        return normalized;
    }

    public ZoneId validateTimezone(String rawTimezone) {
        if (rawTimezone == null || rawTimezone.isBlank()) {
            throw new IllegalArgumentException("timezone must be a valid IANA timezone identifier (e.g. Asia/Kolkata, Europe/London, America/New_York)");
        }
        String tz = rawTimezone.trim();
        if (!AVAILABLE_ZONES.contains(tz)) {
            throw new IllegalArgumentException("Unsupported or non-IANA timezone identifier: '" + rawTimezone + "'");
        }
        return ZoneId.of(tz);
    }

    /**
     * Computes the next unambiguous UTC instant strictly after {@code afterInstant} in {@code timezone}.
     * Spring's {@link CronExpression#next(ZonedDateTime)} operates on {@link ZonedDateTime}:
     * - During spring-forward gaps (nonexistent local times), it advances to the next valid local time.
     * - During fall-back overlaps (ambiguous local times), advancing from {@code ZonedDateTime.ofInstant(afterInstant, zone)}
     *   progresses monotonically in UTC without re-selecting an already-elapsed UTC instant.
     */
    public Instant nextFireInstant(String cronExpression, String timezone, Instant afterInstant) {
        String normalized = normalizeAndValidateCron(cronExpression);
        ZoneId zone = validateTimezone(timezone);
        CronExpression cron = CronExpression.parse(normalized);
        ZonedDateTime base = ZonedDateTime.ofInstant(afterInstant, zone);
        ZonedDateTime next = cron.next(base);
        if (next == null) {
            throw new IllegalArgumentException("Cron expression '" + cronExpression + "' produces no future fire times");
        }
        return next.toInstant();
    }

    public List<Instant> previewNextFireInstants(String cronExpression, String timezone, Instant afterInstant, int count) {
        int bounded = Math.max(1, Math.min(count, 20));
        List<Instant> result = new ArrayList<>(bounded);
        Instant cursor = afterInstant;
        for (int i = 0; i < bounded; i++) {
            Instant next = nextFireInstant(cronExpression, timezone, cursor);
            result.add(next);
            cursor = next;
        }
        return result;
    }

    /**
     * Collects missed fire instants starting from {@code firstDueInstant} up to {@code nowInstant},
     * bounded by {@code windowStartInstant} and {@code maxCount} to prevent execution storms.
     * Jumps directly to {@code windowStartInstant} when {@code firstDueInstant} predates the window
     * and parses the cron expression once per call.
     */
    public List<Instant> collectMissedFireInstants(
            String cronExpression,
            String timezone,
            Instant firstDueInstant,
            Instant nowInstant,
            Instant windowStartInstant,
            int maxCount
    ) {
        List<Instant> fires = new ArrayList<>();
        if (firstDueInstant.isAfter(nowInstant) || maxCount <= 0) {
            return fires;
        }
        String normalized = normalizeAndValidateCron(cronExpression);
        ZoneId zone = validateTimezone(timezone);
        CronExpression cron = CronExpression.parse(normalized);

        Instant cursor = firstDueInstant;
        if (cursor.isBefore(windowStartInstant)) {
            ZonedDateTime jumped = cron.next(ZonedDateTime.ofInstant(windowStartInstant.minusNanos(1), zone));
            if (jumped == null) {
                return fires;
            }
            cursor = jumped.toInstant();
        }

        while (!cursor.isAfter(nowInstant) && fires.size() < maxCount) {
            fires.add(cursor);
            ZonedDateTime next = cron.next(ZonedDateTime.ofInstant(cursor, zone));
            if (next == null) {
                break;
            }
            Instant nextInstant = next.toInstant();
            if (!nextInstant.isAfter(cursor)) {
                break;
            }
            cursor = nextInstant;
        }
        return fires;
    }

    /**
     * Finds the single most recent missed fire instant within {@code [windowStartInstant, nowInstant]},
     * bounded by a safety iteration cap so high-frequency crons cannot spin unboundedly.
     */
    public Instant findLatestMissedFireInstant(
            String cronExpression,
            String timezone,
            Instant firstDueInstant,
            Instant nowInstant,
            Instant windowStartInstant
    ) {
        if (firstDueInstant.isAfter(nowInstant)) {
            return null;
        }
        String normalized = normalizeAndValidateCron(cronExpression);
        ZoneId zone = validateTimezone(timezone);
        CronExpression cron = CronExpression.parse(normalized);

        Instant cursor = firstDueInstant;
        if (cursor.isBefore(windowStartInstant)) {
            ZonedDateTime jumped = cron.next(ZonedDateTime.ofInstant(windowStartInstant.minusNanos(1), zone));
            if (jumped == null) {
                return null;
            }
            cursor = jumped.toInstant();
        }

        Instant latest = null;
        int guard = 0;
        final int maxScan = 100_000;
        while (!cursor.isAfter(nowInstant) && guard < maxScan) {
            latest = cursor;
            guard++;
            ZonedDateTime next = cron.next(ZonedDateTime.ofInstant(cursor, zone));
            if (next == null) {
                break;
            }
            Instant nextInstant = next.toInstant();
            if (!nextInstant.isAfter(cursor)) {
                break;
            }
            cursor = nextInstant;
        }
        return latest;
    }
}
