package com.psymate.billing.service;

import com.psymate.billing.dto.BillingPaymentDto;
import com.psymate.billing.dto.PaymentAssembler;
import com.psymate.billing.dto.RecordPaymentRequest;
import com.psymate.billing.model.BillingException;
import com.psymate.billing.model.BillingNumbering;
import com.psymate.billing.model.Invoice;
import com.psymate.billing.model.InvoiceEvent;
import com.psymate.billing.model.Payment;
import com.psymate.billing.repository.InvoiceEventRepository;
import com.psymate.billing.repository.InvoiceRepository;
import com.psymate.billing.repository.PaymentRepository;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.shared.problem.FieldProblem;
import com.psymate.shared.problem.ProblemException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Paiements (M15-10, L5.4 ; G Q90, Q95) : enregistrement sur une facture émise ou, pour un
 * remboursement, sur un avoir ; annulation. Chaque écriture verrouille d'abord la facture ({@code
 * select … for update}) : {@code paid_cents} est tenu dans la même transaction que la ligne {@code
 * payment}, et deux paiements d'une même facture se suivent (le second voit le reste dû diminué).
 * Statut ({@code due}, {@code partial}, {@code paid}) et retard ne sont pas stockés : ils découlent
 * de {@code paid_cents} à chaque lecture (L3.2).
 *
 * <p>Un paiement n'est jamais supprimé et son montant ne change jamais : une erreur se corrige en
 * l'annulant ({@code cancelled_at}) puis en en saisissant un autre. Historique de la facture :
 * {@code payment_recorded} et {@code payment_cancelled} avec {@code detail = { paymentId, mode }},
 * sans montant. Ni nom, ni montant journalisé (G Q95).
 */
@Service
public class PaymentService {

  private final InvoiceRepository invoices;
  private final PaymentRepository payments;
  private final InvoiceEventRepository events;
  private final BillingSettingsService settings;
  private final PaymentAssembler assembler;
  private final Clock clock;

  public PaymentService(
      InvoiceRepository invoices,
      PaymentRepository payments,
      InvoiceEventRepository events,
      BillingSettingsService settings,
      PaymentAssembler assembler,
      Clock clock) {
    this.invoices = invoices;
    this.payments = payments;
    this.events = events;
    this.settings = settings;
    this.assembler = assembler;
    this.clock = clock;
  }

  // ---- règles pures (testées unitairement)

  /**
   * Nature du paiement que reçoit un document, ou 409 INVOICE_NOT_PAYABLE : une facture émise
   * reçoit un paiement ({@code payment}) ; un avoir dont le remboursement dû est positif reçoit un
   * remboursement ({@code refund}) ; un brouillon, une facture annulée et un avoir sans
   * remboursement dû ne reçoivent rien.
   */
  static String payableKind(String kind, String storedStatus, long refundDueCents) {
    if (!Invoice.ISSUED.equals(storedStatus)) {
      throw BillingException.invoiceNotPayable();
    }
    if (Invoice.KIND_INVOICE.equals(kind)) {
      return Payment.KIND_PAYMENT;
    }
    if (refundDueCents > 0L) {
      return Payment.KIND_REFUND;
    }
    throw BillingException.invoiceNotPayable();
  }

  /** Un mode est accepté s'il figure dans les réglages ; {@code other} l'est toujours (L5.4). */
  static boolean modeAccepted(String mode, List<String> acceptedModes) {
    return Payment.MODE_OTHER.equals(mode) || acceptedModes.contains(mode);
  }

  /**
   * Règles métier des champs, toutes ensemble : {@code mode} MODE_NOT_ACCEPTED pour un paiement
   * dont le mode n'est pas accepté (un remboursement n'y est pas soumis : les modes acceptés sont
   * ceux par lesquels le praticien reçoit) ; {@code receivedOn} OUT_OF_RANGE dans le futur. La
   * forme (montant entier positif, mode connu, date présente) est déjà contrôlée par Jakarta
   * Validation.
   */
  static List<FieldProblem> paymentProblems(
      String paymentKind,
      String mode,
      LocalDate receivedOn,
      List<String> acceptedModes,
      LocalDate today) {
    List<FieldProblem> problems = new ArrayList<>();
    if (Payment.KIND_PAYMENT.equals(paymentKind) && !modeAccepted(mode, acceptedModes)) {
      problems.add(new FieldProblem("mode", "MODE_NOT_ACCEPTED"));
    }
    if (receivedOn.isAfter(today)) {
      problems.add(new FieldProblem("receivedOn", "OUT_OF_RANGE"));
    }
    return problems;
  }

  // ---- écriture

  /**
   * Enregistre un paiement (facture émise) ou un remboursement (avoir) et répond le paiement créé.
   * Ordre : forme du corps (Jakarta), verrou du document (404 INVOICE_NOT_FOUND), 409
   * INVOICE_NOT_PAYABLE, 422 VALIDATION_FAILED (mode, date), puis 409 AMOUNT_EXCEEDS_BALANCE : un
   * 409 de montant dit que tout le reste est bon.
   */
  @Transactional
  public BillingPaymentDto record(UUID invoiceId, RecordPaymentRequest request) {
    CurrentPractitioner me = me();
    Invoice invoice =
        invoices.findForUpdate(invoiceId, me.id()).orElseThrow(BillingException::invoiceNotFound);
    String kind = payableKind(invoice.getKind(), invoice.getStatus(), invoice.getRefundDueCents());
    boolean refund = Payment.KIND_REFUND.equals(kind);
    List<FieldProblem> problems =
        paymentProblems(
            kind,
            request.mode(),
            request.receivedOn(),
            refund ? List.of() : settings.acceptedModes(me.id()),
            today());
    if (!problems.isEmpty()) {
      throw BillingException.invalidFields(problems);
    }
    long remaining = refund ? invoice.refundRemainingCents() : invoice.balanceDueCents();
    if (request.amount() > remaining) {
      throw refund
          ? BillingException.amountExceedsRefundDue(remaining)
          : BillingException.amountExceedsBalance(remaining);
    }
    OffsetDateTime now = now();
    Payment payment =
        recordOn(
            invoice,
            me,
            kind,
            request.mode(),
            request.amount(),
            request.receivedOn(),
            BillingSettingsService.blankToNull(request.reference()),
            BillingSettingsService.blankToNull(request.note()),
            now,
            now);
    invoices.flush();
    return assembler.toDto(payment, invoice.getNumber());
  }

  /**
   * Écrit un paiement déjà contrôlé sur un document verrouillé par l'appelant : la ligne {@code
   * payment}, {@code paid_cents} du document, l'événement {@code payment_recorded} daté de {@code
   * eventAt} (l'émission « déjà réglée » le place juste après {@code issued}, M15-09).
   */
  Payment recordOn(
      Invoice invoice,
      CurrentPractitioner me,
      String kind,
      String mode,
      long amountCents,
      LocalDate receivedOn,
      String reference,
      String note,
      OffsetDateTime now,
      OffsetDateTime eventAt) {
    Payment payment =
        payments.save(
            Payment.of(
                UUID.randomUUID(),
                me.tenantId(),
                me.id(),
                invoice.getId(),
                kind,
                mode,
                amountCents,
                receivedOn,
                reference,
                note,
                now));
    if (payment.isRefund()) {
      invoice.recordRefund(amountCents, now);
    } else {
      invoice.recordPayment(amountCents, now);
    }
    events.save(
        new InvoiceEvent(
            UUID.randomUUID(),
            invoice.getId(),
            InvoiceEvent.PAYMENT_RECORDED,
            eventAt,
            detail(payment)));
    return payment;
  }

  /**
   * Annule un paiement du praticien (404 PAYMENT_NOT_FOUND sinon) et le répond : {@code
   * cancelled_at} posé, {@code paid_cents} du document diminué (le reste dû revient), la ligne
   * gardée, événement {@code payment_cancelled}. Idempotent : un paiement déjà annulé est répondu
   * tel quel, sans nouvel événement (avant tout autre contrôle). Un paiement ({@code kind payment})
   * d'une facture qui porte un avoir émis ne s'annule pas (409 PAYMENT_NOT_CANCELLABLE) : le
   * remboursement dû de l'avoir en dépend ; un remboursement, lui, s'annule toujours. Verrous : la
   * facture d'abord (l'émission d'un avoir la verrouille aussi), puis le paiement.
   */
  @Transactional
  public BillingPaymentDto cancel(UUID paymentId) {
    CurrentPractitioner me = me();
    UUID invoiceId =
        payments.findInvoiceIdOf(paymentId, me.id()).orElseThrow(BillingException::paymentNotFound);
    Invoice invoice =
        invoices.findForUpdate(invoiceId, me.id()).orElseThrow(BillingException::paymentNotFound);
    Payment payment =
        payments.findForUpdate(paymentId, me.id()).orElseThrow(BillingException::paymentNotFound);
    if (payment.isCancelled()) {
      return assembler.toDto(payment, invoice.getNumber());
    }
    if (!payment.isRefund()
        && invoices.existsByCancelsInvoiceIdAndPractitionerIdAndKindAndStatus(
            invoice.getId(), me.id(), Invoice.KIND_CREDIT_NOTE, Invoice.ISSUED)) {
      // Le remboursement dû d'un avoir a été calculé sur ce qui était payé : annuler un paiement
      // après coup rembourserait de l'argent jamais reçu.
      throw BillingException.paymentNotCancellable();
    }
    OffsetDateTime now = now();
    if (payment.cancel(now)) {
      invoice.cancelPayment(payment.getAmountCents(), now);
      events.save(
          new InvoiceEvent(
              UUID.randomUUID(),
              invoice.getId(),
              InvoiceEvent.PAYMENT_CANCELLED,
              now,
              detail(payment)));
      invoices.flush();
    }
    return assembler.toDto(payment, invoice.getNumber());
  }

  /** Détail d'historique d'un paiement : identifiant et mode, jamais le montant. */
  private static Map<String, Object> detail(Payment payment) {
    Map<String, Object> detail = new LinkedHashMap<>();
    detail.put("paymentId", payment.getId().toString());
    detail.put("mode", payment.getMode());
    return detail;
  }

  /** Aujourd'hui au jour de Europe/Paris, selon l'horloge injectée. */
  private LocalDate today() {
    return LocalDate.now(clock.withZone(BillingNumbering.ZONE));
  }

  private OffsetDateTime now() {
    return OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS);
  }

  private static CurrentPractitioner me() {
    return CurrentPractitioner.get()
        .orElseThrow(() -> new ProblemException(401, "UNAUTHENTICATED", "Session requise."));
  }
}
