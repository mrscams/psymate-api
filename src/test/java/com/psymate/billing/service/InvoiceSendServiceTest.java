package com.psymate.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.groups.Tuple.tuple;

import com.psymate.billing.dto.SendInvoiceRequest;
import com.psymate.billing.model.CreditNoteAmounts;
import com.psymate.billing.model.Invoice;
import com.psymate.billing.model.InvoiceTotals;
import com.psymate.shared.problem.FieldProblem;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Règles pures de l'envoi par e-mail (M15-11) : adresse, objet, variables. */
class InvoiceSendServiceTest {

  private static final String NBSP = " ";
  private static final OffsetDateTime NOW =
      OffsetDateTime.of(2026, 11, 28, 9, 0, 0, 0, ZoneOffset.UTC);

  @Test
  void anAddressIsASingleBareAddress() {
    assertThat(InvoiceSendService.validAddress("lea.m@example.test")).isTrue();
    assertThat(InvoiceSendService.validAddress("a+b@sous.domaine.example.fr")).isTrue();
    assertThat(InvoiceSendService.validAddress(null)).isFalse();
    assertThat(InvoiceSendService.validAddress("")).isFalse();
    assertThat(InvoiceSendService.validAddress("lea")).isFalse();
    assertThat(InvoiceSendService.validAddress("lea@example")).isFalse();
    assertThat(InvoiceSendService.validAddress("a@example.test, b@example.test")).isFalse();
    assertThat(InvoiceSendService.validAddress("a@example.test;b@example.test")).isFalse();
    assertThat(InvoiceSendService.validAddress("Léa <lea@example.test>")).isFalse();
    assertThat(InvoiceSendService.validAddress("lea@example.test\r\nBcc: x@example.test"))
        .isFalse();
    assertThat(InvoiceSendService.validAddress("a".repeat(310) + "@example.test")).isFalse();
  }

  @Test
  void theRecipientMustBeValidAndTheSubjectOnOneLine() {
    assertThat(
            InvoiceSendService.requestProblems(
                new SendInvoiceRequest(" lea@example.test ", "Facture", "Bonjour", "invoice")))
        .isEmpty();
    assertThat(
            InvoiceSendService.requestProblems(
                new SendInvoiceRequest(null, "Facture\nBcc: x", "Bonjour", "invoice")))
        .extracting(FieldProblem::field, FieldProblem::code)
        .containsExactly(tuple("to", "EMAIL_INVALID"), tuple("subject", "INVALID_VALUE"));
  }

  @Test
  void theVariablesAreReplacedAndEverythingElseIsKept() {
    Invoice invoice =
        Invoice.draft(
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            UUID.randomUUID(),
            "Nour Khalil",
            null,
            LocalDate.of(2026, 11, 20),
            "days_15",
            null,
            NOW);
    invoice.issue(
        "F-2026-0144",
        Map.of("name", "Claire Moreau"),
        LocalDate.of(2026, 12, 5),
        InvoiceTotals.ofSubtotal(123_450, "health_exempt", null),
        "billing/invoice/x.pdf",
        NOW);
    invoice.recordPayment(3450, NOW);
    Map<String, String> values = InvoiceSendService.variables(invoice);
    assertThat(
            InvoiceSendService.fill(
                "Facture {numéro} de {montant}, reste {reste dû} avant le {échéance} {autre}",
                values))
        .isEqualTo(
            "Facture F-2026-0144 de 1"
                + NBSP
                + "234,50"
                + NBSP
                + "€, reste 1"
                + NBSP
                + "200,00"
                + NBSP
                + "€ avant le 05/12/2026 {autre}");

    Invoice note =
        Invoice.creditNote(
            UUID.randomUUID(),
            invoice,
            "AV-2026-0001",
            LocalDate.of(2026, 11, 28),
            null,
            "wrong_amount",
            null,
            Map.of("name", "Claire Moreau"),
            CreditNoteAmounts.of(0, 123_450, 3450, 0, 0, 6000, false, "health_exempt", null),
            "billing/invoice/y.pdf",
            NOW);
    Map<String, String> noteValues = InvoiceSendService.variables(note);
    assertThat(noteValues.get("{montant}")).isEqualTo("-60,00" + NBSP + "€");
    assertThat(noteValues.get("{reste dû}")).isEqualTo("0,00" + NBSP + "€");
    assertThat(noteValues.get("{échéance}")).isEqualTo("28/11/2026");
  }
}
