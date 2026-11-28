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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;
import org.springframework.data.domain.Persistable;

/**
 * Facture ou avoir (table {@code invoice}, V18, L4 ; G Q88). M15-08 crée et modifie des brouillons
 * ({@code status = draft}, {@code kind = invoice}) : tout s'y modifie, et le brouillon se supprime
 * physiquement avec ses lignes et son historique (E9, {@code on delete cascade}). Émise ({@code
 * issued}) ou annulée ({@code void}), une facture ne change plus et ne se supprime jamais : {@link
 * #requireDraft} refuse toute écriture (409 INVOICE_ISSUED). L'émission ({@link #issue} : numéro,
 * instantané de l'émetteur {@code issuer_snapshot}, montants figés, PDF) vient de M15-09, qui tient
 * aussi {@code paid_cents} pour un paiement enregistré à l'émission ; paiements et avoirs de M15-10
 * et M15-11. Sur un avoir, {@code paid_cents} compte les remboursements non annulés (M15-10).
 *
 * <p>Montants en centimes entiers (G Q84). Pour un brouillon, {@code subtotal_cents}, {@code
 * vat_cents} et {@code total_cents} sont recalculés à chaque écriture avec les réglages du moment ;
 * la lecture recalcule la TVA avec les réglages courants (le bloc {@code issuer} d'un brouillon
 * reflète les réglages du moment, L5.3). Le destinataire ({@code recipient_name}, {@code
 * recipient_address}) est une donnée de la facture, posée à la création depuis l'identité de
 * facturation du patient et son profil, modifiable sur un brouillon. Aucun texte clinique, aucune
 * association JPA : identifiants en UUID nus. {@code @DynamicUpdate} : une écriture ne réécrit que
 * les colonnes changées.
 */
@Entity
@Table(name = "invoice")
@DynamicUpdate
public class Invoice implements Persistable<UUID> {

  public static final String KIND_INVOICE = "invoice";
  public static final String KIND_CREDIT_NOTE = "credit_note";

  public static final String DRAFT = "draft";
  public static final String ISSUED = "issued";
  public static final String VOID = "void";

  /** Échéance choisie : une date ({@code due_on}). */
  public static final String DUE_DATE = "date";

  /** Échéances d'une facture ({@code invoice.due_term}, V18). */
  public static final List<String> DUE_TERMS = List.of("on_receipt", "days_15", "days_30", "date");

  /** Échéance d'un avoir : il n'a rien à régler, son échéance est sa date d'émission. */
  public static final String DUE_ON_RECEIPT = "on_receipt";

  /** Motifs d'un avoir ({@code invoice.reason_code}, L5.3). */
  public static final List<String> REASON_CODES =
      List.of("session_cancelled", "wrong_amount", "wrong_recipient", "other");

  /** Motif libre : le texte du motif est alors obligatoire. */
  public static final String REASON_OTHER = "other";

  @Id private UUID id;

  @Column(nullable = false, updatable = false)
  private UUID tenantId;

  @Column(nullable = false, updatable = false)
  private UUID practitionerId;

  @Column(nullable = false)
  private UUID patientId;

  @Column(nullable = false, updatable = false)
  private String kind;

  @Column(nullable = false)
  private String status;

  private String number;

  @Column(updatable = false)
  private UUID cancelsInvoiceId;

  private String recipientName;

  private String recipientAddress;

  @Column(nullable = false)
  private LocalDate issueDate;

  @Column(nullable = false)
  private String dueTerm;

  private LocalDate dueOn;

  private String footerNote;

  private String reasonCode;

  private String reasonText;

  @JdbcTypeCode(SqlTypes.JSON)
  private Map<String, Object> issuerSnapshot;

  @Column(nullable = false)
  private long subtotalCents;

  @Column(nullable = false)
  private long vatCents;

  @Column(nullable = false)
  private long totalCents;

  @Column(nullable = false)
  private long paidCents;

  @Column(nullable = false)
  private long creditedCents;

  @Column(nullable = false)
  private long refundDueCents;

  private String pdfStorageKey;

  @Column(nullable = false, updatable = false)
  private OffsetDateTime createdAt;

  @Column(nullable = false)
  private OffsetDateTime updatedAt;

  private OffsetDateTime issuedAt;

  private OffsetDateTime voidedAt;

  @Transient private boolean isNew = true;

  protected Invoice() {}

  /**
   * Nouveau brouillon de facture : sans numéro, sans instantané, montants à zéro jusqu'au premier
   * calcul ({@link #changeTotals}).
   */
  public static Invoice draft(
      UUID id,
      UUID tenantId,
      UUID practitionerId,
      UUID patientId,
      String recipientName,
      String recipientAddress,
      LocalDate issueDate,
      String dueTerm,
      String footerNote,
      OffsetDateTime now) {
    Invoice i = new Invoice();
    i.id = Objects.requireNonNull(id);
    i.tenantId = Objects.requireNonNull(tenantId);
    i.practitionerId = Objects.requireNonNull(practitionerId);
    i.patientId = Objects.requireNonNull(patientId);
    i.kind = KIND_INVOICE;
    i.status = DRAFT;
    i.recipientName = recipientName;
    i.recipientAddress = recipientAddress;
    i.issueDate = Objects.requireNonNull(issueDate);
    i.dueTerm = Objects.requireNonNull(dueTerm);
    i.footerNote = footerNote;
    i.createdAt = Objects.requireNonNull(now);
    i.updatedAt = now;
    return i;
  }

  /**
   * Avoir émis d'emblée (G Q91, M15-11 ; pas de brouillon d'avoir) sur une facture émise : même
   * patient, numéro de la suite des avoirs, destinataire de la facture d'origine, instantané de
   * l'émetteur, montants négatifs ({@link CreditNoteAmounts} en valeur absolue, rangés avec le
   * signe moins : un avoir retire), remboursement dû positif ({@code refund_due_cents}), échéance à
   * sa date d'émission, PDF rangé sous {@code pdfStorageKey}.
   */
  public static Invoice creditNote(
      UUID id,
      Invoice cancelled,
      String number,
      LocalDate issueDate,
      String footerNote,
      String reasonCode,
      String reasonText,
      Map<String, Object> issuerSnapshot,
      CreditNoteAmounts amounts,
      String pdfStorageKey,
      OffsetDateTime now) {
    Invoice c = new Invoice();
    c.id = Objects.requireNonNull(id);
    c.tenantId = cancelled.tenantId;
    c.practitionerId = cancelled.practitionerId;
    c.patientId = cancelled.patientId;
    c.kind = KIND_CREDIT_NOTE;
    c.status = ISSUED;
    c.number = Objects.requireNonNull(number);
    c.cancelsInvoiceId = Objects.requireNonNull(cancelled.id);
    c.recipientName = cancelled.recipientName;
    c.recipientAddress = cancelled.recipientAddress;
    c.issueDate = Objects.requireNonNull(issueDate);
    c.dueTerm = DUE_ON_RECEIPT;
    c.dueOn = issueDate;
    c.footerNote = footerNote;
    c.reasonCode = Objects.requireNonNull(reasonCode);
    c.reasonText = reasonText;
    c.issuerSnapshot = new LinkedHashMap<>(Objects.requireNonNull(issuerSnapshot));
    c.subtotalCents = Math.negateExact(amounts.subtotal());
    c.vatCents = Math.negateExact(amounts.vat());
    c.totalCents = Math.negateExact(amounts.total());
    c.refundDueCents = amounts.refundDue();
    c.pdfStorageKey = Objects.requireNonNull(pdfStorageKey);
    c.createdAt = Objects.requireNonNull(now);
    c.updatedAt = now;
    c.issuedAt = now;
    return c;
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

  public UUID getTenantId() {
    return tenantId;
  }

  public UUID getPractitionerId() {
    return practitionerId;
  }

  public UUID getPatientId() {
    return patientId;
  }

  public String getKind() {
    return kind;
  }

  public String getStatus() {
    return status;
  }

  public String getNumber() {
    return number;
  }

  public UUID getCancelsInvoiceId() {
    return cancelsInvoiceId;
  }

  public String getRecipientName() {
    return recipientName;
  }

  public String getRecipientAddress() {
    return recipientAddress;
  }

  public LocalDate getIssueDate() {
    return issueDate;
  }

  public String getDueTerm() {
    return dueTerm;
  }

  public LocalDate getDueOn() {
    return dueOn;
  }

  public String getFooterNote() {
    return footerNote;
  }

  /** Instantané de l'émetteur d'un document émis (M15-09) ; null pour un brouillon. */
  public Map<String, Object> getIssuerSnapshot() {
    return issuerSnapshot == null ? null : new LinkedHashMap<>(issuerSnapshot);
  }

  public long getSubtotalCents() {
    return subtotalCents;
  }

  public long getVatCents() {
    return vatCents;
  }

  public long getTotalCents() {
    return totalCents;
  }

  public long getPaidCents() {
    return paidCents;
  }

  public long getCreditedCents() {
    return creditedCents;
  }

  public long getRefundDueCents() {
    return refundDueCents;
  }

  public OffsetDateTime getCreatedAt() {
    return createdAt;
  }

  public OffsetDateTime getUpdatedAt() {
    return updatedAt;
  }

  /** Clé du PDF rangé chiffré à l'émission (M15-09) ; null pour un brouillon. */
  public String getPdfStorageKey() {
    return pdfStorageKey;
  }

  public OffsetDateTime getIssuedAt() {
    return issuedAt;
  }

  /** Annulée en totalité par un avoir (M15-11) ; null sinon. */
  public OffsetDateTime getVoidedAt() {
    return voidedAt;
  }

  /** Motif d'un avoir (M15-11) ; null pour une facture. */
  public String getReasonCode() {
    return reasonCode;
  }

  /** Texte du motif d'un avoir ; null sans texte. */
  public String getReasonText() {
    return reasonText;
  }

  /**
   * Avoir émis sur cette facture (G Q91, M15-11) : {@code credited_cents} augmente du total crédité
   * ; s'il annule la dernière ligne non créditée, la facture passe à {@code void} ({@code
   * voided_at}). Rien d'autre ne change : ni les lignes, ni les montants, ni le destinataire.
   * Réservé à une facture émise, verrouillée par l'appelant ; le crédit cumulé ne dépasse jamais le
   * total (contrôlé par l'appelant, défense en profondeur ici).
   */
  public void credit(long amountCents, boolean voids, OffsetDateTime now) {
    if (!KIND_INVOICE.equals(kind) || !ISSUED.equals(status)) {
      throw new IllegalStateException("avoir sur un document qui n'est pas une facture émise");
    }
    long credited = Math.addExact(this.creditedCents, amountCents);
    if (amountCents < 0L || credited > totalCents) {
      throw new IllegalStateException("crédit négatif ou au-delà du total de la facture");
    }
    this.creditedCents = credited;
    if (voids) {
      this.status = VOID;
      this.voidedAt = Objects.requireNonNull(now);
    }
    this.updatedAt = Objects.requireNonNull(now);
  }

  public boolean isDraft() {
    return DRAFT.equals(status);
  }

  /** Seul un brouillon se modifie ou se supprime (G Q88) : sinon 409 INVOICE_ISSUED. */
  public void requireDraft() {
    if (!isDraft()) {
      throw BillingException.invoiceIssued();
    }
  }

  /** Patient du brouillon (tant qu'aucune ligne de séance, vérifié par l'appelant). */
  public void changePatient(UUID patientId, OffsetDateTime now) {
    requireDraft();
    this.patientId = Objects.requireNonNull(patientId);
    this.updatedAt = Objects.requireNonNull(now);
  }

  /** Destinataire du brouillon : nom et adresse, déjà validés. */
  public void changeRecipient(String name, String address, OffsetDateTime now) {
    requireDraft();
    this.recipientName = name;
    this.recipientAddress = address;
    this.updatedAt = Objects.requireNonNull(now);
  }

  /** Date d'émission prévue, échéance et date d'échéance (null hors échéance {@code date}). */
  public void changeDates(
      LocalDate issueDate, String dueTerm, LocalDate dueOn, OffsetDateTime now) {
    requireDraft();
    this.issueDate = Objects.requireNonNull(issueDate);
    this.dueTerm = Objects.requireNonNull(dueTerm);
    this.dueOn = DUE_DATE.equals(dueTerm) ? Objects.requireNonNull(dueOn) : null;
    this.updatedAt = Objects.requireNonNull(now);
  }

  /** Mention de bas de page du brouillon ; null l'efface. */
  public void changeFooterNote(String footerNote, OffsetDateTime now) {
    requireDraft();
    this.footerNote = footerNote;
    this.updatedAt = Objects.requireNonNull(now);
  }

  /**
   * Émission (G Q88, Q89, M15-09) : numéro attribué, instantané de l'émetteur, échéance effective
   * (L3.2), montants figés, clé du PDF rangé. Le destinataire ({@code recipient_name}, {@code
   * recipient_address}) et la date d'émission sont ceux du brouillon, figés avec lui. Seul un
   * brouillon s'émet (409 INVOICE_ISSUED sinon) ; ensuite plus rien ne change hors des compteurs de
   * paiement et d'avoir.
   */
  public void issue(
      String number,
      Map<String, Object> issuerSnapshot,
      LocalDate dueOn,
      InvoiceTotals totals,
      String pdfStorageKey,
      OffsetDateTime now) {
    requireDraft();
    this.status = ISSUED;
    this.number = Objects.requireNonNull(number);
    this.issuerSnapshot = new LinkedHashMap<>(Objects.requireNonNull(issuerSnapshot));
    this.dueOn = Objects.requireNonNull(dueOn);
    this.subtotalCents = totals.subtotal();
    this.vatCents = totals.vat();
    this.totalCents = totals.total();
    this.pdfStorageKey = Objects.requireNonNull(pdfStorageKey);
    this.issuedAt = Objects.requireNonNull(now);
    this.updatedAt = now;
  }

  /**
   * Paiement enregistré sur une facture émise (G Q90) : {@code paid_cents} tenu dans la même
   * transaction que la ligne {@code payment} ; payé plus crédité ne dépasse jamais le total.
   */
  public void recordPayment(long amountCents, OffsetDateTime now) {
    if (!ISSUED.equals(status) || !KIND_INVOICE.equals(kind)) {
      throw new IllegalStateException("paiement sur une facture qui n'est pas émise");
    }
    long paid = Math.addExact(this.paidCents, amountCents);
    if (Math.addExact(paid, creditedCents) > totalCents) {
      // Défense en profondeur : l'appelant a déjà répondu 409 AMOUNT_EXCEEDS_BALANCE.
      throw new IllegalStateException("paiement au-delà du reste dû");
    }
    this.paidCents = paid;
    this.updatedAt = Objects.requireNonNull(now);
  }

  /**
   * Remboursement enregistré sur un avoir (G Q90, M15-10) : {@code paid_cents} de l'avoir compte ce
   * qui a été remboursé, dans la même transaction que la ligne {@code payment} ; il ne dépasse
   * jamais {@code refund_due_cents} (contrôlé par l'appelant, qui répond 409).
   */
  public void recordRefund(long amountCents, OffsetDateTime now) {
    if (!KIND_CREDIT_NOTE.equals(kind) || !ISSUED.equals(status)) {
      throw new IllegalStateException("remboursement hors d'un avoir émis");
    }
    long refunded = Math.addExact(this.paidCents, amountCents);
    if (refunded > refundDueCents) {
      throw new IllegalStateException("remboursement au-delà du remboursement dû");
    }
    this.paidCents = refunded;
    this.updatedAt = Objects.requireNonNull(now);
  }

  /**
   * Paiement ou remboursement annulé (M15-10) : {@code paid_cents} diminue de son montant, le reste
   * dû (ou le remboursement dû d'un avoir) revient. Permis aussi sur une facture annulée depuis :
   * l'annulation corrige une saisie, elle ne modifie pas le document.
   */
  public void cancelPayment(long amountCents, OffsetDateTime now) {
    if (isDraft()) {
      throw new IllegalStateException("paiement annulé sur un brouillon");
    }
    long paid = this.paidCents - amountCents;
    if (amountCents <= 0 || paid < 0) {
      throw new IllegalStateException("annulation d'un paiement inconnu de la facture");
    }
    this.paidCents = paid;
    this.updatedAt = Objects.requireNonNull(now);
  }

  /** Reste dû d'une facture émise : total moins payé moins crédité, jamais négatif (L3.2). */
  public long balanceDueCents() {
    return InvoiceTotals.balanceDue(totalCents, paidCents, creditedCents);
  }

  /**
   * Remboursement encore dû d'un avoir : {@code refund_due_cents} moins les remboursements non
   * annulés ({@code paid_cents} de l'avoir), jamais négatif ; 0 pour une facture.
   */
  public long refundRemainingCents() {
    if (!KIND_CREDIT_NOTE.equals(kind)) {
      return 0L;
    }
    return Math.max(0L, refundDueCents - paidCents);
  }

  /** Montants du brouillon, recalculés à chaque écriture (L3.2). */
  public void changeTotals(InvoiceTotals totals, OffsetDateTime now) {
    requireDraft();
    this.subtotalCents = totals.subtotal();
    this.vatCents = totals.vat();
    this.totalCents = totals.total();
    this.updatedAt = Objects.requireNonNull(now);
  }
}
