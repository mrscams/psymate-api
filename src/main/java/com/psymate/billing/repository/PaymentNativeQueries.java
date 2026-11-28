package com.psymate.billing.repository;

import com.psymate.billing.model.PaymentCursor;
import com.psymate.billing.model.PaymentJournalRow;
import com.psymate.billing.model.PaymentTotals;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

/**
 * SQL natif du journal des paiements (M15-10, G Q38 : fragment Spring Data sur l'{@code
 * EntityManager} du module). Ne lit que les tables de billing : {@code payment} et {@code invoice}
 * (numéro, patient, montants de la facture pour {@code partial}). Chaque requête est filtrée par
 * praticien. Période : date de réception de {@code from} à {@code to} inclus, chaque borne
 * facultative (null : sans borne) ; {@code mode} null : tous les modes.
 */
public interface PaymentNativeQueries {

  /**
   * Une page du journal : paiements et remboursements, annulés compris, par date de réception
   * décroissante puis identifiant décroissant, après {@code after} s'il est donné ; au plus {@code
   * limit + 1} lignes (la dernière dit qu'il reste une page).
   */
  List<PaymentJournalRow> journal(
      UUID practitionerId,
      LocalDate from,
      LocalDate to,
      String mode,
      PaymentCursor after,
      int limit);

  /**
   * Totaux de toute la période (pas d'une page) : paiements non annulés, remboursements déduits,
   * par mode.
   */
  PaymentTotals totals(UUID practitionerId, LocalDate from, LocalDate to, String mode);

  /**
   * Lignes de l'export : paiements et remboursements non annulés de la période, du plus ancien au
   * plus récent (date de réception, instant de saisie, identifiant).
   */
  List<PaymentJournalRow> exportRows(UUID practitionerId, LocalDate from, LocalDate to);
}
