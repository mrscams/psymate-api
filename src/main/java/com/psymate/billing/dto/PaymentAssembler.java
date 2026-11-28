package com.psymate.billing.dto;

import com.psymate.billing.model.BillableFigures;
import com.psymate.billing.model.BillingOutstanding;
import com.psymate.billing.model.BillingRate;
import com.psymate.billing.model.InvoiceRecipients.Recipient;
import com.psymate.billing.model.Payment;
import com.psymate.billing.model.PaymentJournalRow;
import com.psymate.billing.model.PaymentTotals;
import com.psymate.patients.api.PatientBillingView;
import java.util.List;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * Paiements, journal et chiffres vers DTO REST (M15-10, L5.4), écrit à la main : la réponse mêle
 * l'entité ou la ligne lue en SQL, le numéro du document payé et le patient lu par la façade des
 * patients. Montants en centimes entiers (G Q84).
 */
@Component
public class PaymentAssembler {

  /** Paiement ({@code Payment} de L5.4) avec le numéro de sa facture ou de son avoir. */
  public BillingPaymentDto toDto(Payment p, String invoiceNumber) {
    return new BillingPaymentDto(
        p.getId(),
        p.getInvoiceId(),
        invoiceNumber,
        p.getKind(),
        p.getMode(),
        p.getAmountCents(),
        p.getReceivedOn(),
        p.getReference(),
        p.getNote(),
        p.getCancelledAt() == null ? null : p.getCancelledAt().toInstant());
  }

  /** Élément du journal ; {@code patient} null si la façade ne le connaît pas (jamais attendu). */
  public PaymentJournalItemDto toItem(PaymentJournalRow r, PatientBillingView patient) {
    return new PaymentJournalItemDto(
        r.id(),
        r.invoiceId(),
        r.invoiceNumber(),
        r.kind(),
        r.mode(),
        r.amountCents(),
        r.receivedOn(),
        r.reference(),
        r.note(),
        r.cancelledAt(),
        patientRef(r.patientId(), patient),
        r.partial());
  }

  /** Page du journal et totaux de la période. */
  public PaymentPageDto toPage(
      List<PaymentJournalItemDto> items, String nextCursor, PaymentTotals totals) {
    return new PaymentPageDto(
        items,
        nextCursor,
        new PaymentTotalsDto(
            totals.amountCents(),
            totals.paymentCount(),
            totals.refundCount(),
            totals.byMode().stream()
                .map(m -> new PaymentModeTotalDto(m.mode(), m.amountCents()))
                .toList()));
  }

  /** Chiffres du bandeau. */
  public BillingSummaryDto toSummary(
      String month, PaymentTotals collected, BillingOutstanding due, BillableFigures billable) {
    return new BillingSummaryDto(
        month,
        collected.amountCents(),
        collected.paymentCount(),
        due.outstandingCents(),
        due.outstandingCount(),
        due.overdueCents(),
        due.overdueCount(),
        due.oldestOverdueDays(),
        billable.count(),
        billable.amountCents(),
        billable.withoutRate());
  }

  /** Facturation d'un patient. */
  public PatientBillingDto toPatientBilling(
      PatientBillingView patient,
      BillingOutstanding due,
      BillableFigures billable,
      BillingRate rate,
      Recipient recipient) {
    return new PatientBillingDto(
        patientRef(patient.id(), patient),
        due.outstandingCents(),
        due.outstandingCount(),
        due.earliestDueOn(),
        billable.count(),
        rate.amountCents(),
        rate.source(),
        new PatientBillingRecipientDto(recipient.name(), recipient.addressLines()));
  }

  private static BillingPatientRefDto patientRef(UUID patientId, PatientBillingView patient) {
    if (patient == null) {
      return new BillingPatientRefDto(patientId, null, false);
    }
    return new BillingPatientRefDto(patient.id(), patient.displayName(), patient.archived());
  }
}
