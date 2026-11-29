package com.psymate.billing.repository;

import com.psymate.billing.model.InvoiceEvent;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.data.repository.query.Param;

/**
 * Accès JPA à {@code invoice_event} (V18), append-only : insertion et lecture seulement, sans
 * aucune méthode de suppression ni de modification (l'entité est {@code @Immutable} ; G Q95 :
 * l'historique n'est jamais supprimé, seule la cascade de V18 l'emporte avec son brouillon, E9).
 * L'appelant a déjà lu la facture au praticien courant.
 */
public interface InvoiceEventRepository extends Repository<InvoiceEvent, UUID> {

  /** Ajoute un événement à l'historique. */
  InvoiceEvent save(InvoiceEvent event);

  /**
   * Instants des événements d'un type inscrits depuis {@code since} sur les documents d'un
   * praticien, du plus ancien au plus récent (plafond d'envois, qui survit à un redémarrage).
   */
  @Query(
      """
      select e.at from InvoiceEvent e
      where e.kind = :kind and e.at > :since
        and e.invoiceId in (select i.id from Invoice i where i.practitionerId = :practitionerId)
      order by e.at asc
      """)
  List<OffsetDateTime> timesSince(
      @Param("practitionerId") UUID practitionerId,
      @Param("kind") String kind,
      @Param("since") OffsetDateTime since);

  /** Historique d'une facture, du plus ancien au plus récent. */
  List<InvoiceEvent> findByInvoiceIdOrderByAtAscIdAsc(UUID invoiceId);
}
