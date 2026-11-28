package com.psymate.billing.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.psymate.billing.model.InvoiceTotals;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * Retard au jour de Europe/Paris avec une horloge injectée (M15-10, G Q88) : une facture échue le
 * 15 juin passe en retard le 16 juin à minuit, heure de Paris, pas à minuit UTC.
 */
class BillingSummaryServiceTest {

  private static final LocalDate DUE_ON = LocalDate.of(2026, 6, 15);

  private static boolean overdueAt(String instant) {
    Clock clock = Clock.fixed(Instant.parse(instant), ZoneOffset.UTC);
    return InvoiceTotals.overdue(
        "invoice", "issued", DUE_ON, 6000L, BillingSummaryService.parisToday(clock));
  }

  @Test
  void overdueTurnsOnTheDayAfterTheDueDateAtParisMidnightInSummer() {
    // 23 h 59 59 à Paris (heure d'été, UTC+2) le jour de l'échéance : pas encore en retard.
    assertThat(overdueAt("2026-06-15T21:59:59Z")).isFalse();
    // Minuit à Paris le lendemain, alors qu'il est encore le 15 juin en UTC : en retard.
    assertThat(overdueAt("2026-06-15T22:00:00Z")).isTrue();
  }

  @Test
  void overdueFollowsParisMidnightInWinterToo() {
    Clock lateEvening = Clock.fixed(Instant.parse("2026-12-01T22:59:59Z"), ZoneOffset.UTC);
    Clock midnight = Clock.fixed(Instant.parse("2026-12-01T23:00:00Z"), ZoneOffset.UTC);
    LocalDate dueOn = LocalDate.of(2026, 12, 1);
    assertThat(BillingSummaryService.parisToday(lateEvening)).isEqualTo(dueOn);
    assertThat(BillingSummaryService.parisToday(midnight)).isEqualTo(dueOn.plusDays(1));
    assertThat(
            InvoiceTotals.overdue(
                "invoice", "issued", dueOn, 1L, BillingSummaryService.parisToday(midnight)))
        .isTrue();
  }

  @Test
  void aPaidInvoiceIsNeverOverdue() {
    Clock clock = Clock.fixed(Instant.parse("2026-07-01T10:00:00Z"), ZoneOffset.UTC);
    assertThat(
            InvoiceTotals.overdue(
                "invoice", "issued", DUE_ON, 0L, BillingSummaryService.parisToday(clock)))
        .isFalse();
  }
}
