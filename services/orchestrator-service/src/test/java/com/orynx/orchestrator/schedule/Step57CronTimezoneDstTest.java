package com.orynx.orchestrator.schedule;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class Step57CronTimezoneDstTest {

    private final CronScheduleCalculator calculator = new CronScheduleCalculator();

    @Test
    void normalizesFiveAndSixFieldCronExpressions() {
        assertThat(calculator.normalizeAndValidateCron("*/15 * * * *"))
                .isEqualTo("0 */15 * * * *");
        assertThat(calculator.normalizeAndValidateCron("0 30 9 * * MON-FRI"))
                .isEqualTo("0 30 9 * * MON-FRI");

        assertThatThrownBy(() -> calculator.normalizeAndValidateCron("* * * *"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> calculator.normalizeAndValidateCron("0 * * * * * *"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> calculator.normalizeAndValidateCron("invalid cron expr"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validatesStrictIanaTimezones() {
        assertThat(calculator.validateTimezone("UTC")).isEqualTo(ZoneId.of("UTC"));
        assertThat(calculator.validateTimezone("Asia/Kolkata")).isEqualTo(ZoneId.of("Asia/Kolkata"));
        assertThat(calculator.validateTimezone("Europe/London")).isEqualTo(ZoneId.of("Europe/London"));
        assertThat(calculator.validateTimezone("America/New_York")).isEqualTo(ZoneId.of("America/New_York"));

        assertThatThrownBy(() -> calculator.validateTimezone("+05:30"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> calculator.validateTimezone("Invalid/Zone"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> calculator.validateTimezone("  "))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void computesAsiaKolkataUtcConversionDeterministically() {
        Instant before = ZonedDateTime.of(2026, 5, 10, 8, 0, 0, 0, ZoneId.of("Asia/Kolkata")).toInstant();
        Instant next = calculator.nextFireInstant("0 0 9 * * *", "Asia/Kolkata", before);

        ZonedDateTime ist = next.atZone(ZoneId.of("Asia/Kolkata"));
        assertThat(ist.getHour()).isEqualTo(9);
        assertThat(ist.getMinute()).isEqualTo(0);
        assertThat(next).isEqualTo(Instant.parse("2026-05-10T03:30:00Z"));
    }

    @Test
    void handlesAmericaNewYorkSpringForwardNonexistentHourAndFallBackOverlap() {
        ZoneId ny = ZoneId.of("America/New_York");

        // Spring-forward: 2026-03-08 02:00 EST jumps to 03:00 EDT (02:30 does not exist)
        Instant beforeSpring = ZonedDateTime.of(2026, 3, 8, 1, 0, 0, 0, ny).toInstant();
        Instant springNext = calculator.nextFireInstant("0 30 2 * * *", "America/New_York", beforeSpring);
        assertThat(springNext).isAfter(beforeSpring);
        assertThat(springNext.atZone(ny).getHour()).isNotEqualTo(1);

        // Fall-back: 2026-11-01 02:00 EDT falls back to 01:00 EST (01:30 occurs twice)
        Instant beforeFall = ZonedDateTime.of(2026, 11, 1, 0, 30, 0, 0, ny).toInstant();
        Instant first = calculator.nextFireInstant("0 30 1 * * *", "America/New_York", beforeFall);
        Instant second = calculator.nextFireInstant("0 30 1 * * *", "America/New_York", first);
        assertThat(first).isAfter(beforeFall);
        assertThat(second).isAfter(first);
    }

    @Test
    void handlesEuropeLondonDstAndPreviewMonotonicity() {
        ZoneId london = ZoneId.of("Europe/London");
        Instant before = ZonedDateTime.of(2026, 3, 29, 0, 30, 0, 0, london).toInstant();
        List<Instant> preview = calculator.previewNextFireInstants("0 0 * * * *", "Europe/London", before, 5);

        assertThat(preview).hasSize(5);
        for (int i = 1; i < preview.size(); i++) {
            assertThat(preview.get(i)).isAfter(preview.get(i - 1));
        }
    }
}
