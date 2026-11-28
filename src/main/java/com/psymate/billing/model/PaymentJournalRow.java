package com.psymate.billing.model;

import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/**
 * Ligne du journal des paiements (M15-10), lue en SQL dans {@code payment} et {@code invoice} : le
 * paiement, le numéro du document payé (facture, ou avoir d'un remboursement), son patient et
 * {@code partial}.
 *
 * <p>{@code partial} : paiement ({@code kind = payment}) qui ne solde pas la facture, c'est-à-dire
 * dont le montant est inférieur à ce qui restait dû juste avant lui : total de la facture, moins
 * ses avoirs (crédit du moment), moins les paiements non annulés de la même facture reçus avant lui
 * (ordre : date de réception, instant de saisie, identifiant). Toujours false pour un
 * remboursement. Calculé de la même façon pour un paiement annulé (son annulation ne compte pas) ;
 * un paiement annulé ne compte pas dans le reste dû vu par les autres.
 */
public record PaymentJournalRow(
    UUID id,
    UUID invoiceId,
    String invoiceNumber,
    String kind,
    String mode,
    long amountCents,
    LocalDate receivedOn,
    String reference,
    String note,
    Instant cancelledAt,
    UUID patientId,
    boolean partial) {

  /** Montant signé : négatif pour un remboursement. */
  public long signedAmountCents() {
    return Payment.KIND_REFUND.equals(kind) ? -amountCents : amountCents;
  }
}
