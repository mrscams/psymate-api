package com.psymate.billing.service;

import com.psymate.billing.model.BillingException;
import com.psymate.billing.model.BillingIssuer;
import com.psymate.billing.model.BillingNumbering;
import com.psymate.billing.model.Invoice;
import com.psymate.billing.model.Payment;
import com.psymate.billing.repository.InvoiceRepository;
import com.psymate.billing.repository.PaymentRepository;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.shared.i18n.ServedLanguage;
import com.psymate.shared.problem.ProblemException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Reçu d'un paiement (GET /api/payments/{id}/receipt, M15-10, G Q93) : PDF rendu à la demande,
 * jamais rangé, par le moteur des factures ({@link InvoicePdfRenderer}), A4, en français quelle que
 * soit la langue servie. Émetteur : l'instantané de la facture payée (celui de son émission) ;
 * destinataire : celui de la facture. Le reçu d'un remboursement porte le numéro de l'avoir. Un
 * paiement annulé garde son reçu, barré d'un filigrane « Annulé » et d'une mention datée. La note
 * du paiement n'y figure pas (elle est pour le praticien seul).
 */
@Service
public class PaymentReceiptService {

  private static final DateTimeFormatter LONG_DATE =
      DateTimeFormatter.ofPattern("d MMMM uuuu", ServedLanguage.FR.locale());

  private static final DateTimeFormatter SHORT_DATE =
      DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT);

  private final PaymentRepository payments;
  private final InvoiceRepository invoices;
  private final InvoicePdfService pdfs;
  private final InvoicePdfRenderer renderer;
  private final BillingTexts texts;
  private final Clock clock;

  public PaymentReceiptService(
      PaymentRepository payments,
      InvoiceRepository invoices,
      InvoicePdfService pdfs,
      InvoicePdfRenderer renderer,
      BillingTexts texts,
      Clock clock) {
    this.payments = payments;
    this.invoices = invoices;
    this.pdfs = pdfs;
    this.renderer = renderer;
    this.texts = texts;
    this.clock = clock;
  }

  /**
   * PDF du reçu d'un paiement du praticien (404 PAYMENT_NOT_FOUND sinon) ; fichier {@code
   * recu-{numéro}-{date de réception}.pdf}.
   */
  @Transactional(readOnly = true)
  public InvoicePdfService.PdfFile receipt(UUID paymentId) {
    CurrentPractitioner me = me();
    Payment payment =
        payments
            .findByIdAndPractitionerId(paymentId, me.id())
            .orElseThrow(BillingException::paymentNotFound);
    Invoice invoice =
        invoices
            .findByIdAndPractitionerId(payment.getInvoiceId(), me.id())
            .orElseThrow(BillingException::paymentNotFound);
    byte[] pdf = renderer.render(sheet(payment, invoice, today()));
    return new InvoicePdfService.PdfFile(
        "recu-" + invoice.getNumber() + "-" + payment.getReceivedOn() + ".pdf", pdf);
  }

  /**
   * Feuille du reçu (pure hormis les textes fixes) : émetteur, titre, numéro du document,
   * destinataire, dates et mode, montant, puis pour un paiement le total de la facture et le reste
   * à régler à ce jour ; mentions (phrase de reçu, annulation, date d'établissement).
   */
  InvoiceSheet sheet(Payment payment, Invoice invoice, LocalDate today) {
    BillingIssuer issuer = BillingIssuer.fromSnapshot(invoice.getIssuerSnapshot());
    boolean refund = payment.isRefund();
    String amount = InvoicePdfService.euros(payment.getAmountCents());
    String mode = pdfs.modeLabel(payment.getMode());
    String number = invoice.getNumber() == null ? "" : invoice.getNumber();

    List<InvoiceSheet.Meta> meta = new ArrayList<>();
    meta.add(
        new InvoiceSheet.Meta(
            text(refund ? "receipt.refundedOn" : "receipt.receivedOn"),
            LONG_DATE.format(payment.getReceivedOn())));
    meta.add(new InvoiceSheet.Meta(text("receipt.mode"), PaymentJournalService.capitalized(mode)));
    if (payment.getReference() != null && !payment.getReference().isBlank()) {
      meta.add(new InvoiceSheet.Meta(text("receipt.reference"), payment.getReference().strip()));
    }
    meta.add(
        new InvoiceSheet.Meta(
            text(refund ? "receipt.creditNoteDate" : "receipt.invoiceDate"),
            LONG_DATE.format(invoice.getIssueDate())));

    List<InvoiceSheet.Total> totals = new ArrayList<>();
    totals.add(
        new InvoiceSheet.Total(
            text(refund ? "receipt.amount.refund" : "receipt.amount"), amount, true));
    if (!refund) {
      totals.add(
          new InvoiceSheet.Total(
              text("receipt.invoiceTotal"),
              InvoicePdfService.euros(invoice.getTotalCents()),
              false));
      totals.add(
          new InvoiceSheet.Total(
              text("receipt.balanceDue"),
              InvoicePdfService.euros(invoice.balanceDueCents()),
              false));
    }

    List<String> legal = new ArrayList<>();
    legal.add(
        text(refund ? "receipt.statement.refund" : "receipt.statement")
            .replace("{amount}", amount)
            .replace("{mode}", mode)
            .replace("{date}", SHORT_DATE.format(payment.getReceivedOn()))
            .replace("{number}", number));
    if (payment.isCancelled()) {
      legal.add(
          text("receipt.cancelled")
              .replace(
                  "{date}",
                  SHORT_DATE.format(
                      payment
                          .getCancelledAt()
                          .atZoneSameInstant(BillingNumbering.ZONE)
                          .toLocalDate())));
    }
    legal.add(text("receipt.madeOn").replace("{date}", LONG_DATE.format(today)));

    return new InvoiceSheet(
        payment.isCancelled() ? text("watermark.cancelled") : null,
        issuer.name() == null ? "" : issuer.name(),
        pdfs.issuerLines(issuer),
        text(refund ? "receipt.title.refund" : "receipt.title"),
        text(refund ? "receipt.creditNote" : "receipt.invoice").replace("{number}", number),
        text(refund ? "receipt.to" : "receipt.from"),
        invoice.getRecipientName() == null ? "" : invoice.getRecipientName(),
        InvoicePdfService.addressLines(invoice.getRecipientAddress()),
        meta,
        List.of(),
        List.of(),
        totals,
        legal,
        null,
        InvoicePdfService.footer(issuer));
  }

  private String text(String key) {
    return texts.pdf(key);
  }

  private LocalDate today() {
    return LocalDate.now(clock.withZone(BillingNumbering.ZONE));
  }

  private static CurrentPractitioner me() {
    return CurrentPractitioner.get()
        .orElseThrow(() -> new ProblemException(401, "UNAUTHENTICATED", "Session requise."));
  }
}
