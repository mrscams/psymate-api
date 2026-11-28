package com.psymate.billing.model;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.Table;
import jakarta.persistence.Transient;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;
import org.springframework.data.domain.Persistable;

/**
 * Paiement ou remboursement (table {@code payment}, V18, L4 ; G Q90). Jamais supprimé (G Q95) : une
 * annulation pose {@code cancelled_at} ({@link #cancel}, M15-10) ; aucun autre champ ne change
 * après l'insertion, le montant moins que tout autre. Montant en centimes entiers, strictement
 * positif (G Q84). M15-09 écrit le paiement d'une facture émise « déjà réglée » ({@code
 * alreadyPaid}) ; M15-10 les autres : paiement ({@code payment}) d'une facture, remboursement
 * ({@code refund}) d'un avoir. Aucune association JPA : UUID nus. {@code @DynamicUpdate} :
 * l'annulation ne réécrit que {@code cancelled_at}.
 */
@Entity
@Table(name = "payment")
@DynamicUpdate
public class Payment implements Persistable<UUID> {

  /** Nature d'un paiement reçu ({@code payment.kind}). */
  public static final String KIND_PAYMENT = "payment";

  /** Nature d'un remboursement, rattaché à un avoir ({@code payment.kind}, G Q90). */
  public static final String KIND_REFUND = "refund";

  /** Mode toujours accepté, même absent des réglages (L5.4). */
  public static final String MODE_OTHER = "other";

  /** Modes de paiement ({@code payment.mode}, V18). */
  public static final List<String> MODES = List.of("transfer", "cheque", "cash", "card", "other");

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private UUID tenantId;

  @Column(nullable = false, updatable = false)
  private UUID practitionerId;

  @Column(nullable = false, updatable = false)
  private UUID invoiceId;

  @Column(nullable = false, updatable = false)
  private String kind;

  @Column(nullable = false, updatable = false)
  private String mode;

  @Column(nullable = false, updatable = false)
  private long amountCents;

  @Column(nullable = false, updatable = false)
  private LocalDate receivedOn;

  @Column(updatable = false)
  private String reference;

  @Column(updatable = false)
  private String note;

  private OffsetDateTime cancelledAt;

  @Column(nullable = false, updatable = false)
  private OffsetDateTime createdAt;

  @Transient private boolean isNew = true;

  protected Payment() {}

  /** Nouveau paiement reçu sur une facture ({@code kind = payment}), sans note. */
  public static Payment received(
      UUID id,
      UUID tenantId,
      UUID practitionerId,
      UUID invoiceId,
      String mode,
      long amountCents,
      LocalDate receivedOn,
      String reference,
      OffsetDateTime now) {
    return of(
        id,
        tenantId,
        practitionerId,
        invoiceId,
        KIND_PAYMENT,
        mode,
        amountCents,
        receivedOn,
        reference,
        null,
        now);
  }

  /**
   * Nouveau paiement ({@code payment}) ou remboursement ({@code refund}), montant strictement
   * positif.
   */
  public static Payment of(
      UUID id,
      UUID tenantId,
      UUID practitionerId,
      UUID invoiceId,
      String kind,
      String mode,
      long amountCents,
      LocalDate receivedOn,
      String reference,
      String note,
      OffsetDateTime now) {
    if (amountCents <= 0) {
      throw new IllegalArgumentException("montant d'un paiement strictement positif");
    }
    if (!KIND_PAYMENT.equals(kind) && !KIND_REFUND.equals(kind)) {
      throw new IllegalArgumentException("nature d'un paiement : payment ou refund");
    }
    Payment p = new Payment();
    p.id = Objects.requireNonNull(id);
    p.tenantId = Objects.requireNonNull(tenantId);
    p.practitionerId = Objects.requireNonNull(practitionerId);
    p.invoiceId = Objects.requireNonNull(invoiceId);
    p.kind = kind;
    p.mode = Objects.requireNonNull(mode);
    p.amountCents = amountCents;
    p.receivedOn = Objects.requireNonNull(receivedOn);
    p.reference = reference;
    p.note = note;
    p.createdAt = Objects.requireNonNull(now);
    return p;
  }

  /**
   * Annule le paiement (M15-10) : pose {@code cancelled_at}, rien d'autre ; la ligne reste (G Q95).
   * Idempotent : un paiement déjà annulé garde sa date d'annulation.
   *
   * @return true si le paiement vient d'être annulé, false s'il l'était déjà
   */
  public boolean cancel(OffsetDateTime now) {
    if (cancelledAt != null) {
      return false;
    }
    cancelledAt = Objects.requireNonNull(now);
    return true;
  }

  @PostLoad
  @PostPersist
  void markNotNew() {
    this.isNew = false;
  }

  @Override
  public UUID getId() {
    return id;
  }

  @Override
  public boolean isNew() {
    return isNew;
  }

  public UUID getPractitionerId() {
    return practitionerId;
  }

  public UUID getInvoiceId() {
    return invoiceId;
  }

  public String getKind() {
    return kind;
  }

  public String getMode() {
    return mode;
  }

  public long getAmountCents() {
    return amountCents;
  }

  public LocalDate getReceivedOn() {
    return receivedOn;
  }

  public String getReference() {
    return reference;
  }

  public String getNote() {
    return note;
  }

  public OffsetDateTime getCancelledAt() {
    return cancelledAt;
  }

  public OffsetDateTime getCreatedAt() {
    return createdAt;
  }

  public boolean isCancelled() {
    return cancelledAt != null;
  }

  public boolean isRefund() {
    return KIND_REFUND.equals(kind);
  }
}
