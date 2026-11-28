package com.psymate.billing.model;

import java.util.List;

/**
 * Totaux du journal des paiements sur toute une période (M15-10, L5.4), calculés en SQL : paiements
 * non annulés seulement, remboursements déduits.
 *
 * @param amountCents somme nette en centimes : paiements moins remboursements
 * @param paymentCount nombre de paiements ({@code kind = payment})
 * @param refundCount nombre de remboursements ({@code kind = refund})
 * @param byMode somme nette par mode, dans l'ordre de {@link Payment#MODES}, modes présents
 *     seulement
 */
public record PaymentTotals(
    long amountCents, int paymentCount, int refundCount, List<ModeAmount> byMode) {

  public PaymentTotals {
    byMode = List.copyOf(byMode);
  }

  /** Somme nette d'un mode, en centimes. */
  public record ModeAmount(String mode, long amountCents) {}
}
