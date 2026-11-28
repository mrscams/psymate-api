package com.psymate.billing.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.psymate.billing.model.PaymentCursor;
import com.psymate.billing.model.PaymentJournalRow;
import com.psymate.patients.api.PatientBillingView;
import com.psymate.shared.problem.FieldProblem;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Export du journal (M15-10) : montants, cellules, période, contenu du CSV avec et sans nom. */
class PaymentJournalServiceTest {

  private static final UUID PATIENT = UUID.randomUUID();

  private final InvoicePdfService pdfs =
      new InvoicePdfService(null, null, null, null, null, null, new BillingTexts());

  private final PaymentJournalService service =
      new PaymentJournalService(null, null, null, pdfs, null, new BillingTexts(), null, null);

  private static PaymentJournalRow row(
      String number, String kind, String mode, long cents, String reference) {
    return new PaymentJournalRow(
        UUID.randomUUID(),
        UUID.randomUUID(),
        number,
        kind,
        mode,
        cents,
        LocalDate.of(2026, 11, 5),
        reference,
        "note privée",
        null,
        PATIENT,
        false);
  }

  @Test
  void amountsAreEurosWithACommaWithoutLocale() {
    assertThat(PaymentJournalService.csvAmount(6000)).isEqualTo("60,00");
    assertThat(PaymentJournalService.csvAmount(5)).isEqualTo("0,05");
    assertThat(PaymentJournalService.csvAmount(123_456)).isEqualTo("1234,56");
    assertThat(PaymentJournalService.csvAmount(-1250)).isEqualTo("-12,50");
    assertThat(PaymentJournalService.csvAmount(0)).isEqualTo("0,00");
  }

  @Test
  void cellsAreQuotedWhenNeededAndFormulasAreDefused() {
    assertThat(PaymentJournalService.csvCell("Chèque 123", true)).isEqualTo("Chèque 123");
    assertThat(PaymentJournalService.csvCell("a;b", true)).isEqualTo("\"a;b\"");
    assertThat(PaymentJournalService.csvCell("dit \"x\"", true)).isEqualTo("\"dit \"\"x\"\"\"");
    assertThat(PaymentJournalService.csvCell("=SOMME(A1)", true)).isEqualTo("'=SOMME(A1)");
    assertThat(PaymentJournalService.csvCell("-12", false)).isEqualTo("-12");
    assertThat(PaymentJournalService.csvCell(null, true)).isEmpty();
  }

  @Test
  void anExportCoversAtMostOneYear() {
    LocalDate jan1 = LocalDate.of(2026, 1, 1);
    assertThat(PaymentJournalService.exportPeriodProblems(jan1, LocalDate.of(2026, 12, 31)))
        .isEmpty();
    assertThat(PaymentJournalService.exportPeriodProblems(jan1, LocalDate.of(2027, 1, 1)))
        .containsExactly(new FieldProblem("to", "OUT_OF_RANGE"));
    assertThat(PaymentJournalService.exportPeriodProblems(jan1, jan1.minusDays(1)))
        .containsExactly(new FieldProblem("to", "OUT_OF_RANGE"));
    assertThat(PaymentJournalService.exportPeriodProblems(null, null))
        .containsExactly(new FieldProblem("from", "REQUIRED"), new FieldProblem("to", "REQUIRED"));
  }

  @Test
  void theDefaultCsvHasABomSemicolonsCrlfAndNoName() {
    PatientBillingView theo =
        new PatientBillingView(
            PATIENT, UUID.randomUUID(), "Théo B.", "Théo", "Bernard", null, false);
    String csv =
        service.csv(
            List.of(
                row("F-2026-0001", "payment", "cheque", 6000, "Chèque 1234567"),
                row("AV-2026-0001", "refund", "transfer", 2000, null)),
            Map.of(PATIENT, theo),
            false);
    assertThat(csv)
        .isEqualTo(
            "\uFEFFDate;Numéro;Mode;Référence;Montant\r\n"
                + "05/11/2026;F-2026-0001;Chèque;Chèque 1234567;60,00\r\n"
                + "05/11/2026;AV-2026-0001;Virement;;-20,00\r\n");
    assertThat(csv).doesNotContain("Théo").doesNotContain("Bernard").doesNotContain("note");
  }

  @Test
  void withFullNameTheCsvCarriesTheNameAfterTheNumber() {
    PatientBillingView theo =
        new PatientBillingView(
            PATIENT, UUID.randomUUID(), "Théo B.", "Théo", "Bernard", null, false);
    String csv =
        service.csv(
            List.of(row("F-2026-0001", "payment", "cash", 4500, null)),
            Map.of(PATIENT, theo),
            true);
    assertThat(csv)
        .isEqualTo(
            "\uFEFFDate;Numéro;Nom;Mode;Référence;Montant\r\n"
                + "05/11/2026;F-2026-0001;Théo Bernard;Espèces;;45,00\r\n");
  }

  @Test
  void theCursorRoundTripsAndRefusesGarbage() {
    PaymentCursor cursor = new PaymentCursor(LocalDate.of(2026, 11, 5), UUID.randomUUID());
    assertThat(PaymentCursor.decode(cursor.encode())).isEqualTo(cursor);
    assertThatThrownBy(() -> PaymentCursor.decode("pas un curseur"))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
