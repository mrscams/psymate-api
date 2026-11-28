package com.psymate.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import com.psymate.billing.dto.CreateCreditNoteRequest;
import com.psymate.billing.model.BillingIssuer;
import com.psymate.shared.problem.FieldProblem;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Règles pures des avoirs (M15-11) : corps de la demande, émetteur de l'avoir. */
class CreditNoteServiceTest {

  private static final UUID A = UUID.randomUUID();
  private static final UUID B = UUID.randomUUID();

  private static CreateCreditNoteRequest request(
      String scope, List<UUID> lineIds, String reasonCode, String reasonText) {
    return new CreateCreditNoteRequest(scope, lineIds, reasonCode, reasonText, "AV-2026-0001");
  }

  @Test
  void aFullCreditNoteNeedsNoLinesAndRefusesSome() {
    assertThat(CreditNoteService.requestProblems(request("full", null, "session_cancelled", null)))
        .isEmpty();
    assertThat(
            CreditNoteService.requestProblems(
                request("full", List.of(), "session_cancelled", null)))
        .isEmpty();
    assertThat(
            CreditNoteService.requestProblems(
                request("full", List.of(A), "session_cancelled", null)))
        .extracting(FieldProblem::field, FieldProblem::code)
        .containsExactly(tuple("lineIds", "INVALID_VALUE"));
  }

  @Test
  void aLinesCreditNoteNeedsDistinctLines() {
    assertThat(
            CreditNoteService.requestProblems(
                request("lines", List.of(A, B), "wrong_amount", null)))
        .isEmpty();
    assertThat(CreditNoteService.requestProblems(request("lines", null, "wrong_amount", null)))
        .extracting(FieldProblem::field, FieldProblem::code)
        .containsExactly(tuple("lineIds", "REQUIRED"));
    assertThat(CreditNoteService.requestProblems(request("lines", List.of(), "wrong_amount", null)))
        .extracting(FieldProblem::field, FieldProblem::code)
        .containsExactly(tuple("lineIds", "OUT_OF_RANGE"));
    assertThat(
            CreditNoteService.requestProblems(
                request("lines", List.of(A, B, A), "wrong_amount", null)))
        .extracting(FieldProblem::field, FieldProblem::code)
        .containsExactly(tuple("lineIds[2]", "INVALID_VALUE"));
  }

  @Test
  void theOtherReasonNeedsAText() {
    assertThat(CreditNoteService.requestProblems(request("full", null, "other", "Geste")))
        .isEmpty();
    assertThat(CreditNoteService.requestProblems(request("lines", null, "other", "  ")))
        .extracting(FieldProblem::field, FieldProblem::code)
        .containsExactly(tuple("lineIds", "REQUIRED"), tuple("reasonText", "REASON_TEXT_REQUIRED"));
  }

  @Test
  void theCreditNoteIssuerKeepsTheVatOfTheCancelledInvoice() {
    BillingIssuer moment =
        issuer(null, null, "health_exempt", "TVA non applicable, article 261-4-1°", null, null);
    BillingIssuer cancelled =
        issuer("73282932000074", "1 rue A", "liable", null, 2000, "FR40303265045");
    BillingIssuer issuer = CreditNoteService.creditNoteIssuer(moment, cancelled);
    assertThat(issuer.name()).isEqualTo("Claire Moreau");
    assertThat(issuer.siret()).isEqualTo("73282932000074");
    assertThat(issuer.addressLines()).isEqualTo("1 rue A");
    assertThat(issuer.vatRegime()).isEqualTo("liable");
    assertThat(issuer.vatMention()).isNull();
    assertThat(issuer.vatRateBp()).isEqualTo(2000);
    assertThat(issuer.vatNumber()).isEqualTo("FR40303265045");
    assertThat(issuer.bankDetailsShown()).isFalse();

    BillingIssuer current = issuer("44306184100047", "2 rue B", "franchise", "x", null, null);
    assertThat(CreditNoteService.creditNoteIssuer(current, cancelled).siret())
        .isEqualTo("44306184100047");
    assertThat(CreditNoteService.creditNoteIssuer(current, cancelled).addressLines())
        .isEqualTo("2 rue B");
  }

  private static BillingIssuer issuer(
      String siret,
      String address,
      String regime,
      String mention,
      Integer rateBp,
      String vatNumber) {
    return new BillingIssuer(
        "Claire Moreau",
        "Psychologue",
        null,
        siret,
        address,
        "claire@example.test",
        null,
        regime,
        mention,
        rateBp,
        vatNumber,
        null,
        List.of("transfer"),
        true,
        "F",
        "on_receipt",
        null);
  }
}
