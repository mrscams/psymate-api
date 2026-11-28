package com.psymate.billing.model;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** Montants d'un avoir (M15-11, G Q91) : TVA, arrondis, remboursement dû, avoir partiel refusé. */
class CreditNoteAmountsTest {

  @Test
  void aPartialCreditNoteOnAnUnpaidInvoiceOwesNoRefund() {
    CreditNoteAmounts a =
        CreditNoteAmounts.of(0, 18_000, 0, 0, 0, 6000, false, "health_exempt", null);
    assertThat(a).isEqualTo(new CreditNoteAmounts(6000, 0, 6000, 0, false));
  }

  @Test
  void aCreditNoteBeyondWhatIsStillDueOwesTheExcess() {
    // Facture de 120 €, 100 € payés : il restait 20 € ; l'avoir total en rend 100.
    CreditNoteAmounts full =
        CreditNoteAmounts.of(0, 12_000, 10_000, 0, 0, 12_000, true, "health_exempt", null);
    assertThat(full.total()).isEqualTo(12_000);
    assertThat(full.refundDue()).isEqualTo(10_000);
    assertThat(full.completes()).isTrue();
    // Même facture, avoir partiel de 60 € : 40 € à rembourser.
    CreditNoteAmounts partial =
        CreditNoteAmounts.of(0, 12_000, 10_000, 0, 0, 6000, false, "health_exempt", null);
    assertThat(partial.refundDue()).isEqualTo(4000);
  }

  @Test
  void theLastCreditNoteTakesWhatIsLeftOfTheVatSoNothingIsLostToRounding() {
    // Trois lignes de 33,33 € HT à 5,5 % : TVA de la facture arrondie sur 99,99 € = 5,50 €.
    long vat = InvoiceTotals.vat(9999, "liable", 550);
    assertThat(vat).isEqualTo(550);
    CreditNoteAmounts first =
        CreditNoteAmounts.of(vat, 9999 + vat, 0, 0, 0, 3333, false, "liable", 550);
    assertThat(first.vat()).isEqualTo(183);
    CreditNoteAmounts second =
        CreditNoteAmounts.of(vat, 9999 + vat, 0, first.total(), 183, 3333, false, "liable", 550);
    CreditNoteAmounts last =
        CreditNoteAmounts.of(
            vat,
            9999 + vat,
            0,
            first.total() + second.total(),
            first.vat() + second.vat(),
            3333,
            true,
            "liable",
            550);
    assertThat(first.total() + second.total() + last.total()).isEqualTo(9999 + vat);
    assertThat(first.vat() + second.vat() + last.vat()).isEqualTo(vat);
  }

  @Test
  void aPartialCreditNoteMustBePositiveAndStayWithinTheInvoice() {
    // Une remise seule n'est pas un avoir.
    assertThat(CreditNoteAmounts.of(0, 8000, 0, 0, 0, -2000, false, "franchise", null)).isNull();
    assertThat(CreditNoteAmounts.of(0, 8000, 0, 0, 0, 0, false, "franchise", null)).isNull();
    // Facture de 80 € (100 € moins une remise de 20 €) : la ligne de 100 € seule dépasserait.
    assertThat(CreditNoteAmounts.of(0, 8000, 0, 0, 0, 10_000, false, "franchise", null)).isNull();
    // L'avoir qui termine la facture reste permis : il prend ce qui reste.
    CreditNoteAmounts rest = CreditNoteAmounts.of(0, 8000, 0, 0, 0, 8000, true, "franchise", null);
    assertThat(rest.total()).isEqualTo(8000);
  }
}
