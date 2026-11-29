package com.psymate.billing.service;

import com.psymate.billing.dto.SendInvoiceRequest;
import com.psymate.billing.model.BillingException;
import com.psymate.billing.model.BillingIssuer;
import com.psymate.billing.model.Invoice;
import com.psymate.billing.model.InvoiceEvent;
import com.psymate.billing.model.InvoiceTotals;
import com.psymate.billing.repository.InvoiceEventRepository;
import com.psymate.billing.repository.InvoiceRepository;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.identity.api.PractitionerFacade;
import com.psymate.identity.api.PractitionerFacade.PractitionerView;
import com.psymate.shared.problem.FieldProblem;
import com.psymate.shared.problem.ProblemException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Envoi d'une facture ou d'un avoir par e-mail (M15-11, L5.3 {@code send} ; G Q94, Q95). Jamais
 * automatique : seulement à la demande du praticien, avec le texte qu'il a validé.
 *
 * <p>Ordre : forme du corps (Jakarta : {@code subject}, {@code body}, {@code template}), puis
 * règles pures, toutes ensemble (422 VALIDATION_FAILED : {@code to} EMAIL_INVALID, absente comprise
 * ; {@code subject} INVALID_VALUE s'il contient un saut de ligne) ; lecture du document (404
 * INVOICE_NOT_FOUND, 409 INVOICE_NOT_ISSUED pour un brouillon ; une facture annulée et un avoir
 * s'envoient), de son PDF rangé (500 PDF_UNAVAILABLE) ; plafond de 30 envois par heure et par
 * praticien (429 TOO_MANY_EMAILS avec {@code Retry-After} ; chaque tentative compte en mémoire, et
 * les envois réussis sont relus dans l'historique, si bien que le plafond survit à un redémarrage)
 * ; compte au dossier validé seulement (403 ACCOUNT_NOT_APPROVED, M-6) ; envoi <b>synchrone</b>,
 * hors de toute transaction (503 EMAIL_NOT_SENT si le serveur d'envoi échoue, rien n'est inscrit) ;
 * enfin, l'envoi réussi, l'événement d'historique {@code sent} avec {@code detail = { to, template
 * }} (G Q94 : l'adresse est dans l'historique), dans sa propre transaction.
 *
 * <p>Variables remplacées dans l'objet et le message : {@code {numéro}} (numéro du document),
 * {@code {montant}} (total, négatif pour un avoir), {@code {reste dû}} (reste dû d'une facture, 0
 * pour un avoir), {@code {échéance}} (échéance effective, JJ/MM/AAAA) ; montants en euros à virgule
 * ({@code 1 234,50 €}), sans dépendre de la langue. Aucune adresse dans les journaux.
 */
@Service
public class InvoiceSendService {

  /** Plafond d'envois par praticien (G Q94). */
  static final int MAX_SENDS = 30;

  /** Fenêtre glissante du plafond d'envois. */
  static final Duration SEND_WINDOW = Duration.ofHours(1);

  /** Statut de vérification d'un compte dont le dossier est validé. */
  private static final String APPROVED = "approved";

  /** Longueur maximale d'une adresse e-mail (comme {@code display_email}). */
  static final int MAX_ADDRESS = 320;

  /** Une adresse, une seule : ni espace, ni séparateur, ni caractère de contrôle. */
  private static final Pattern ADDRESS =
      Pattern.compile(
          "[^@\\s\\p{Cntrl},;:<>\"()\\[\\]\\\\]+@[^@\\s\\p{Cntrl},;:<>\"()\\[\\]\\\\]+"
              + "\\.[^@\\s\\p{Cntrl},;:<>\"()\\[\\]\\\\.]+");

  private static final DateTimeFormatter DAY =
      DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT);

  /** Document prêt à envoyer, lu dans une transaction en lecture seule. */
  private record Prepared(
      UUID invoiceId,
      String number,
      Map<String, String> variables,
      String replyTo,
      String practitionerName,
      byte[] pdf) {}

  private final InvoiceRepository invoices;
  private final InvoiceEventRepository events;
  private final BillingSettingsService settings;
  private final InvoicePdfService pdfs;
  private final InvoiceMailer mailer;
  private final PractitionerFacade practitioners;
  private final TransactionTemplate readOnly;
  private final TransactionTemplate writing;
  private final BillingWindowCounter sends;
  private final Clock clock;

  public InvoiceSendService(
      InvoiceRepository invoices,
      InvoiceEventRepository events,
      BillingSettingsService settings,
      InvoicePdfService pdfs,
      InvoiceMailer mailer,
      PractitionerFacade practitioners,
      PlatformTransactionManager transactions,
      Clock clock) {
    this.invoices = invoices;
    this.events = events;
    this.settings = settings;
    this.pdfs = pdfs;
    this.mailer = mailer;
    this.practitioners = practitioners;
    this.readOnly = new TransactionTemplate(transactions);
    this.readOnly.setReadOnly(true);
    this.writing = new TransactionTemplate(transactions);
    this.sends = new BillingWindowCounter(MAX_SENDS, SEND_WINDOW, clock);
    this.clock = clock;
  }

  // ---- règles pures (testées unitairement)

  /**
   * Adresse e-mail valide : une seule adresse nue (ni nom, ni liste, ni saut de ligne), 320
   * caractères au plus, lisible par Jakarta Mail en mode strict.
   */
  static boolean validAddress(String value) {
    if (value == null || value.isEmpty() || value.length() > MAX_ADDRESS) {
      return false;
    }
    if (!ADDRESS.matcher(value).matches()) {
      return false;
    }
    try {
      InternetAddress parsed = new InternetAddress(value, true);
      parsed.validate();
      return value.equals(parsed.getAddress()) && parsed.getPersonal() == null;
    } catch (AddressException e) {
      return false;
    }
  }

  /**
   * Règles du corps que Jakarta n'exprime pas : {@code to} EMAIL_INVALID (absente, vide, trop
   * longue, mal formée, plusieurs adresses), {@code subject} INVALID_VALUE s'il contient un saut de
   * ligne (il ouvrirait un en-tête).
   */
  static List<FieldProblem> requestProblems(SendInvoiceRequest r) {
    List<FieldProblem> problems = new ArrayList<>();
    if (!validAddress(r.to() == null ? null : r.to().strip())) {
      problems.add(new FieldProblem("to", "EMAIL_INVALID"));
    }
    if (r.subject() != null && (r.subject().indexOf('\n') >= 0 || r.subject().indexOf('\r') >= 0)) {
      problems.add(new FieldProblem("subject", "INVALID_VALUE"));
    }
    return problems;
  }

  /**
   * Variables d'un document : {@code {numéro}}, {@code {montant}}, {@code {reste dû}}, {@code
   * {échéance}}.
   */
  static Map<String, String> variables(Invoice invoice) {
    boolean creditNote = Invoice.KIND_CREDIT_NOTE.equals(invoice.getKind());
    LocalDate dueOn =
        InvoiceTotals.dueOn(invoice.getDueTerm(), invoice.getIssueDate(), invoice.getDueOn());
    Map<String, String> values = new LinkedHashMap<>();
    values.put("{numéro}", invoice.getNumber());
    values.put("{montant}", InvoicePdfService.euros(invoice.getTotalCents()));
    values.put("{reste dû}", InvoicePdfService.euros(creditNote ? 0L : invoice.balanceDueCents()));
    values.put("{échéance}", DAY.format(dueOn));
    return values;
  }

  /** Texte avec ses variables remplacées ; tout autre texte, accolades comprises, est gardé. */
  static String fill(String text, Map<String, String> values) {
    String filled = text;
    for (Map.Entry<String, String> v : values.entrySet()) {
      filled = filled.replace(v.getKey(), v.getValue());
    }
    return filled;
  }

  // ---- envoi

  /** Envoie la facture ou l'avoir du praticien ; l'appelant répond 202. */
  public void send(UUID invoiceId, SendInvoiceRequest request) {
    CurrentPractitioner me = me();
    List<FieldProblem> problems = requestProblems(request);
    if (!problems.isEmpty()) {
      throw BillingException.invalidFields(problems);
    }
    String to = request.to().strip();
    // Audit de novembre 2026, M-6 : l'envoi part de l'adresse du produit, vers n'importe quel
    // destinataire. Il est réservé aux comptes dont l'administration a validé le dossier ; une
    // simple inscription ne donne pas un canal d'envoi au nom de PsyMate.
    boolean approved =
        practitioners
            .find(me.id())
            .map(PractitionerView::verificationStatus)
            .map(APPROVED::equals)
            .orElse(false);
    if (!approved) {
      throw BillingException.accountNotApproved();
    }
    Prepared prepared = readOnly.execute(status -> prepare(invoiceId, me));

    // Plafond relu dans l'historique : il ne repart pas de zéro au redémarrage de l'API, et il
    // vaut pour toutes ses instances.
    OffsetDateTime now = OffsetDateTime.now(clock);
    List<OffsetDateTime> recent =
        readOnly.execute(
            status -> events.timesSince(me.id(), InvoiceEvent.SENT, now.minus(SEND_WINDOW)));
    if (recent.size() >= MAX_SENDS) {
      Duration wait =
          Duration.between(now, recent.get(recent.size() - MAX_SENDS).plus(SEND_WINDOW));
      throw BillingException.tooManyEmails(Math.max(1, wait.getSeconds() + 1));
    }
    // Vérifié et inscrit d'un seul geste : deux envois simultanés ne dépassent pas le plafond.
    Optional<Duration> blocked = sends.tryRecord(me.id());
    if (blocked.isPresent()) {
      long seconds = blocked.get().getSeconds() + (blocked.get().getNano() > 0 ? 1 : 0);
      throw BillingException.tooManyEmails(seconds);
    }

    mailer.send(
        new InvoiceMailer.InvoiceMail(
            to,
            prepared.replyTo(),
            prepared.practitionerName(),
            fill(request.subject(), prepared.variables()).strip(),
            fill(request.body(), prepared.variables()),
            prepared.number() + ".pdf",
            prepared.pdf()));

    Map<String, Object> detail = new LinkedHashMap<>();
    detail.put("to", to);
    detail.put("template", request.template());
    writing.executeWithoutResult(
        status ->
            events.save(
                new InvoiceEvent(
                    UUID.randomUUID(),
                    prepared.invoiceId(),
                    InvoiceEvent.SENT,
                    OffsetDateTime.now(clock).truncatedTo(ChronoUnit.MICROS),
                    detail)));
  }

  /**
   * Document du praticien (404 INVOICE_NOT_FOUND), émis (409 INVOICE_NOT_ISSUED pour un brouillon),
   * ses variables, son PDF rangé, et l'expéditeur : nom et e-mail affiché du moment.
   */
  private Prepared prepare(UUID invoiceId, CurrentPractitioner me) {
    Invoice invoice =
        invoices
            .findByIdAndPractitionerId(invoiceId, me.id())
            .orElseThrow(BillingException::invoiceNotFound);
    if (invoice.isDraft()) {
      throw BillingException.invoiceNotIssued();
    }
    BillingIssuer issuer = settings.issuerOfTheMoment(me);
    String replyTo = issuer.displayEmail() == null ? null : issuer.displayEmail().strip();
    return new Prepared(
        invoice.getId(),
        invoice.getNumber(),
        variables(invoice),
        validAddress(replyTo) ? replyTo : null,
        issuer.name(),
        pdfs.stored(invoice));
  }

  private static CurrentPractitioner me() {
    return CurrentPractitioner.get()
        .orElseThrow(() -> new ProblemException(401, "UNAUTHENTICATED", "Session requise."));
  }
}
