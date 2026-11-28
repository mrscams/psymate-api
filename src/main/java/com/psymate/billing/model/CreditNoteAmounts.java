package com.psymate.billing.model;

/**
 * Montants d'un avoir (M15-11, G Q91, L3.2), en centimes entiers et <b>en valeur absolue</b> : ce
 * que l'avoir retire de la facture. L'avoir les range négatifs ({@code subtotal_cents}, {@code
 * vat_cents}, {@code total_cents}, comme ses lignes) ; la facture d'origine ajoute {@link #total} à
 * {@code credited_cents}.
 *
 * <ul>
 *   <li><b>Avoir qui termine la facture</b> (il annule toutes les lignes encore non créditées,
 *       portée {@code full} ou {@code lines}) : sous-total = somme des lignes annulées, TVA = TVA
 *       de la facture moins celle des avoirs précédents ; le total crédité atteint alors exactement
 *       le total de la facture, sans écart d'arrondi, et la facture passe à {@code void}.
 *   <li><b>Avoir partiel</b> : sous-total = somme des lignes annulées, TVA = arrondi de ce
 *       sous-total au taux de la facture (même règle que {@link InvoiceTotals#vat}). Il n'est
 *       permis que si son sous-total est positif et si le crédit cumulé ne dépasse pas le total de
 *       la facture (une ligne seule ne peut pas créditer plus que la facture qui porte aussi une
 *       remise).
 *   <li><b>Remboursement dû</b> ({@code refund_due_cents}, règle de M15-10) : ce que le crédit
 *       dépasse du reste dû de la facture au moment de l'émission de l'avoir, jamais négatif.
 * </ul>
 *
 * @param subtotal sous-total crédité, en valeur absolue
 * @param vat TVA créditée, en valeur absolue
 * @param total total crédité (sous-total plus TVA), en valeur absolue
 * @param refundDue remboursement dû à l'émission
 * @param completes l'avoir annule la dernière ligne non créditée : la facture passe à {@code void}
 */
public record CreditNoteAmounts(
    long subtotal, long vat, long total, long refundDue, boolean completes) {

  /**
   * Montants d'un avoir, ou {@code null} si un avoir partiel n'est pas permis (sous-total nul ou
   * négatif, ou crédit cumulé au-delà du total de la facture).
   *
   * @param invoiceVat TVA de la facture d'origine
   * @param invoiceTotal total de la facture d'origine
   * @param paid payé sur la facture (paiements non annulés)
   * @param credited déjà crédité par les avoirs précédents
   * @param previousVat TVA déjà créditée par les avoirs précédents, en valeur absolue
   * @param selectedSubtotal somme des montants des lignes annulées par cet avoir
   * @param completes vrai si ces lignes sont toutes celles qui restaient non créditées
   * @param regime régime de TVA de la facture d'origine (son instantané)
   * @param rateBp taux de TVA de la facture d'origine, en points de base
   */
  public static CreditNoteAmounts of(
      long invoiceVat,
      long invoiceTotal,
      long paid,
      long credited,
      long previousVat,
      long selectedSubtotal,
      boolean completes,
      String regime,
      Integer rateBp) {
    long vat;
    if (completes) {
      vat = Math.subtractExact(invoiceVat, previousVat);
    } else {
      if (selectedSubtotal <= 0L) {
        return null;
      }
      vat = InvoiceTotals.vat(selectedSubtotal, regime, rateBp);
    }
    long total = Math.addExact(selectedSubtotal, vat);
    if (!completes && Math.addExact(credited, total) > invoiceTotal) {
      return null;
    }
    long balanceBefore = InvoiceTotals.balanceDue(invoiceTotal, paid, credited);
    long refundDue = Math.max(0L, total - balanceBefore);
    return new CreditNoteAmounts(selectedSubtotal, vat, total, refundDue, completes);
  }
}
