package com.psymate.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psymate.billing.model.BillingException;
import com.psymate.shared.problem.FieldProblem;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Règles pures de l'enregistrement d'un paiement (M15-10, L5.4 ; G Q90). */
class PaymentServiceTest {

  private static final LocalDate TODAY = LocalDate.of(2026, 11, 28);
  private static final List<String> DEFAULTS = List.of("transfer", "cheque", "cash");

  @Test
  void anIssuedInvoiceReceivesAPaymentAndACreditNoteWithARefundDueARefund() {
    assertThat(PaymentService.payableKind("invoice", "issued", 0L)).isEqualTo("payment");
    assertThat(PaymentService.payableKind("credit_note", "issued", 3000L)).isEqualTo("refund");
  }

  @Test
  void aDraftAVoidInvoiceAndACreditNoteWithoutRefundDueAreNotPayable() {
    for (String[] c :
        new String[][] {{"invoice", "draft"}, {"invoice", "void"}, {"credit_note", "issued"}}) {
      assertThatThrownBy(() -> PaymentService.payableKind(c[0], c[1], 0L))
          .isInstanceOf(BillingException.class)
          .extracting(e -> ((BillingException) e).code())
          .isEqualTo("INVOICE_NOT_PAYABLE");
    }
  }

  @Test
  void otherIsAlwaysAcceptedAndAModeAbsentFromTheSettingsIsNot() {
    assertThat(PaymentService.modeAccepted("other", List.of("cash"))).isTrue();
    assertThat(PaymentService.modeAccepted("cheque", DEFAULTS)).isTrue();
    assertThat(PaymentService.modeAccepted("card", DEFAULTS)).isFalse();
  }

  @Test
  void aPaymentByAModeNotAcceptedOrDatedInTheFutureIsRefusedTogether() {
    assertThat(
            PaymentService.paymentProblems("payment", "card", TODAY.plusDays(1), DEFAULTS, TODAY))
        .containsExactly(
            new FieldProblem("mode", "MODE_NOT_ACCEPTED"),
            new FieldProblem("receivedOn", "OUT_OF_RANGE"));
    assertThat(PaymentService.paymentProblems("payment", "other", TODAY, DEFAULTS, TODAY))
        .isEmpty();
  }

  @Test
  void aRefundIsNotBoundByTheAcceptedModesButStillNotInTheFuture() {
    assertThat(PaymentService.paymentProblems("refund", "card", TODAY, List.of(), TODAY)).isEmpty();
    assertThat(
            PaymentService.paymentProblems("refund", "card", TODAY.plusDays(1), List.of(), TODAY))
        .containsExactly(new FieldProblem("receivedOn", "OUT_OF_RANGE"));
  }
}
