package com.psymate.billing.model;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Paiement (M15-10, G Q90, Q95) : annulation idempotente, montants tenus sur la facture. */
class PaymentTest {

  private static final OffsetDateTime NOW =
      OffsetDateTime.of(2026, 11, 28, 9, 0, 0, 0, ZoneOffset.UTC);

  private static Payment payment(String kind, long cents) {
    return Payment.of(
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        UUID.randomUUID(),
        kind,
        "cheque",
        cents,
        LocalDate.of(2026, 11, 28),
        null,
        null,
        NOW);
  }

  private static Invoice issued(long totalCents) {
    Invoice invoice =
        Invoice.draft(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "Théo Bernard",
            null,
            LocalDate.of(2026, 11, 28),
            "on_receipt",
            null,
            NOW);
    invoice.issue(
        "F-2026-0001",
        Map.of("name", "Dr"),
        LocalDate.of(2026, 11, 28),
        new InvoiceTotals(totalCents, 0, totalCents),
        "billing/invoice/x.pdf",
        NOW);
    return invoice;
  }

  @Test
  void cancellingTwiceKeepsTheFirstDate() {
    Payment p = payment("payment", 6000);
    assertThat(p.cancel(NOW)).isTrue();
    assertThat(p.cancel(NOW.plusHours(1))).isFalse();
    assertThat(p.getCancelledAt()).isEqualTo(NOW);
    assertThat(p.getAmountCents()).isEqualTo(6000);
  }

  @Test
  void aPaymentAmountIsStrictlyPositiveAndItsKindKnown() {
    assertThatThrownBy(() -> payment("payment", 0)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> payment("gift", 100)).isInstanceOf(IllegalArgumentException.class);
    assertThat(payment("refund", 100).isRefund()).isTrue();
  }

  @Test
  void aPartialPaymentThenItsCancellationMoveTheBalanceBackAndForth() {
    Invoice invoice = issued(10_000);
    invoice.recordPayment(4000, NOW);
    assertThat(invoice.balanceDueCents()).isEqualTo(6000);
    assertThat(InvoiceTotals.status("invoice", "issued", 10_000, invoice.getPaidCents(), 0))
        .isEqualTo("partial");
    invoice.recordPayment(6000, NOW);
    assertThat(invoice.balanceDueCents()).isZero();
    // Défense en profondeur : payé plus crédité ne dépasse jamais le total.
    assertThatThrownBy(() -> invoice.recordPayment(1, NOW))
        .isInstanceOf(IllegalStateException.class);
    assertThat(invoice.getPaidCents()).isEqualTo(10_000);
    invoice.cancelPayment(4000, NOW);
    assertThat(invoice.balanceDueCents()).isEqualTo(4000);
    assertThatThrownBy(() -> invoice.cancelPayment(9000, NOW))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> invoice.recordRefund(100, NOW))
        .isInstanceOf(IllegalStateException.class);
  }
}
