package com.psymate.billing.repository;

import com.psymate.billing.model.Payment;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * Accès JPA à {@code payment} (V18, G Q90) : insertion et lecture seulement, sans aucune méthode de
 * suppression (G Q95 : un paiement n'est jamais supprimé ; une annulation pose {@code
 * cancelled_at}, M15-10). Toute lecture par identifiant est filtrée par praticien (un paiement d'un
 * autre praticien est introuvable). Journal, totaux et export en SQL par le fragment {@link
 * PaymentNativeQueries} (G Q38).
 */
public interface PaymentRepository extends Repository<Payment, UUID>, PaymentNativeQueries {

  /** Enregistre un paiement. */
  Payment save(Payment payment);

  /** Paiements d'une facture, du plus ancien au plus récent (date de réception, puis saisie). */
  List<Payment> findByInvoiceIdOrderByReceivedOnAscCreatedAtAscIdAsc(UUID invoiceId);

  /** Paiement du praticien. */
  Optional<Payment> findByIdAndPractitionerId(UUID id, UUID practitionerId);

  /**
   * Facture (ou avoir) d'un paiement du praticien, sans charger le paiement : l'annulation
   * verrouille d'abord la facture, puis relit le paiement sous verrou ({@link #findForUpdate}).
   */
  @Query(
      """
      select p.invoiceId from Payment p
      where p.id = :id and p.practitionerId = :practitionerId
      """)
  Optional<UUID> findInvoiceIdOf(
      @Param("id") UUID id, @Param("practitionerId") UUID practitionerId);

  /**
   * Paiement du praticien, verrouillé jusqu'à la fin de la transaction ({@code select … for
   * update}) : deux annulations du même paiement se suivent (la seconde le voit annulé).
   */
  @Lock(LockModeType.PESSIMISTIC_WRITE)
  @Query(
      """
      select p from Payment p
      where p.id = :id and p.practitionerId = :practitionerId
      """)
  Optional<Payment> findForUpdate(
      @Param("id") UUID id, @Param("practitionerId") UUID practitionerId);
}
