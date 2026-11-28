package com.psymate.billing.service;

import com.psymate.billing.dto.CreateCreditNoteRequest;
import com.psymate.billing.dto.InvoiceDto;
import com.psymate.billing.model.BillableSession;
import com.psymate.billing.model.BillingCounter;
import com.psymate.billing.model.BillingCounterId;
import com.psymate.billing.model.BillingException;
import com.psymate.billing.model.BillingIssuer;
import com.psymate.billing.model.BillingNumbering;
import com.psymate.billing.model.BillingSettings;
import com.psymate.billing.model.CreditNoteAmounts;
import com.psymate.billing.model.Invoice;
import com.psymate.billing.model.InvoiceEvent;
import com.psymate.billing.model.InvoiceLine;
import com.psymate.billing.repository.BillableSessionRepository;
import com.psymate.billing.repository.BillingCounterRepository;
import com.psymate.billing.repository.BillingSettingsRepository;
import com.psymate.billing.repository.InvoiceEventRepository;
import com.psymate.billing.repository.InvoiceLineRepository;
import com.psymate.billing.repository.InvoiceRepository;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.shared.problem.FieldProblem;
import com.psymate.shared.problem.ProblemException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Avoirs (M15-11, L5.3 {@code credit-notes} ; G Q86, Q89, Q91, Q93, Q95). Un avoir est émis
 * d'emblée, sans brouillon, dans une seule transaction, avec la mécanique de l'émission d'une
 * facture ({@link InvoiceIssueService}) :
 *
 * <ol>
 *   <li>forme du corps (Jakarta), puis règles pures du corps, toutes ensemble (422
 *       VALIDATION_FAILED : {@code reasonText} REASON_TEXT_REQUIRED pour le motif {@code other} ;
 *       portée {@code lines} : {@code lineIds} REQUIRED (absent) ou OUT_OF_RANGE (vide), {@code
 *       lineIds[i]} INVALID_VALUE (doublon) ; portée {@code full} : {@code lineIds} INVALID_VALUE
 *       s'il en porte) ;
 *   <li>verrou de la facture ({@code select … for update}, 404 INVOICE_NOT_FOUND) : c'est lui qui
 *       fait attendre l'annulation d'un paiement (409 PAYMENT_NOT_CANCELLABLE de M15-10) ; 409
 *       INVOICE_NOT_ISSUED (brouillon), CREDIT_NOTE_NOT_CREDITABLE (avoir), INVOICE_VOID ;
 *   <li>lignes : {@code lineIds[i]} INVALID_VALUE (ligne d'une autre facture), 409
 *       LINE_ALREADY_CREDITED ({@code lineId}) ; montants ({@link CreditNoteAmounts}) : un avoir
 *       partiel dont le sous-total n'est pas positif ou qui dépasserait le total de la facture
 *       répond {@code lineIds} INVALID_VALUE ;
 *   <li>verrou consultatif des réglages, compteur de la suite des avoirs (praticien, {@code
 *       credit_note}, année du jour de Paris) créé au besoin puis verrouillé ; 409
 *       CREDIT_NOTE_NUMBER_CHANGED avec {@code nextNumber} si {@code expectedNumber} n'est plus le
 *       suivant : un 409 de numéro dit que tout le reste est bon ;
 *   <li>écritures : l'avoir (date d'émission = aujourd'hui à Paris, destinataire de la facture,
 *       instantané de l'émetteur, montants négatifs, {@code refund_due_cents}), ses lignes ({@link
 *       InvoiceLine#creditOf}), {@code credited_cents} de la facture (et {@code void} si plus
 *       aucune ligne ne reste), historique ({@code issued} sur l'avoir ; {@code
 *       credit_note_issued}, puis {@code voided} s'il y a lieu, sur la facture), séances des lignes
 *       annulées rendues à {@code pending} (G Q86) ;
 *   <li>PDF rendu et rangé chiffré avant la validation, avec la règle d'effacement sûr de
 *       l'émission ({@link InvoicePdfService#store}) : un échec annule tout.
 * </ol>
 *
 * <p>Émetteur de l'avoir : identité et coordonnées du moment (SIRET et adresse de la facture si les
 * réglages n'en ont plus), mais régime, taux, mention et numéro de TVA de la facture annulée :
 * l'avoir reprend la TVA qu'il annule. Ni nom, ni montant journalisé.
 */
@Service
public class CreditNoteService {

  /** Portée : toutes les lignes encore non créditées. */
  static final String SCOPE_FULL = "full";

  private final InvoiceRepository invoices;
  private final InvoiceLineRepository lines;
  private final InvoiceEventRepository events;
  private final BillableSessionRepository sessions;
  private final BillingSettingsRepository settingsRows;
  private final BillingCounterRepository counters;
  private final BillingSettingsService settings;
  private final InvoicePdfService pdfs;
  private final InvoiceService reader;
  private final Clock clock;

  public CreditNoteService(
      InvoiceRepository invoices,
      InvoiceLineRepository lines,
      InvoiceEventRepository events,
      BillableSessionRepository sessions,
      BillingSettingsRepository settingsRows,
      BillingCounterRepository counters,
      BillingSettingsService settings,
      InvoicePdfService pdfs,
      InvoiceService reader,
      Clock clock) {
    this.invoices = invoices;
    this.lines = lines;
    this.events = events;
    this.sessions = sessions;
    this.settingsRows = settingsRows;
    this.counters = counters;
    this.settings = settings;
    this.pdfs = pdfs;
    this.reader = reader;
    this.clock = clock;
  }

  // ---- règles pures (testées unitairement)

  /**
   * Règles du corps que Jakarta n'exprime pas, toutes ensemble : texte du motif {@code other},
   * présence, taille et unicité de {@code lineIds} selon la portée.
   */
  static List<FieldProblem> requestProblems(CreateCreditNoteRequest r) {
    List<FieldProblem> problems = new ArrayList<>();
    boolean full = SCOPE_FULL.equals(r.scope());
    List<UUID> ids = r.lineIds();
    if (full) {
      if (ids != null && !ids.isEmpty()) {
        problems.add(new FieldProblem("lineIds", "INVALID_VALUE"));
      }
    } else if (ids == null) {
      problems.add(new FieldProblem("lineIds", "REQUIRED"));
    } else if (ids.isEmpty()) {
      problems.add(new FieldProblem("lineIds", "OUT_OF_RANGE"));
    } else {
      Set<UUID> seen = new HashSet<>();
      for (int i = 0; i < ids.size(); i++) {
        if (!seen.add(ids.get(i))) {
          problems.add(new FieldProblem("lineIds[" + i + "]", "INVALID_VALUE"));
        }
      }
    }
    if (Invoice.REASON_OTHER.equals(r.reasonCode())
        && (r.reasonText() == null || r.reasonText().isBlank())) {
      problems.add(new FieldProblem("reasonText", "REASON_TEXT_REQUIRED"));
    }
    return problems;
  }

  /**
   * Émetteur d'un avoir : identité et coordonnées du moment ({@code moment}), SIRET et adresse de
   * la facture annulée si les réglages n'en ont plus, TVA de la facture annulée ({@code cancelled})
   * ; pas de coordonnées bancaires (un avoir ne se règle pas).
   */
  static BillingIssuer creditNoteIssuer(BillingIssuer moment, BillingIssuer cancelled) {
    return new BillingIssuer(
        moment.name(),
        moment.title(),
        moment.professionalNumber(),
        moment.siret() != null ? moment.siret() : cancelled.siret(),
        moment.addressLines() != null && !moment.addressLines().isBlank()
            ? moment.addressLines()
            : cancelled.addressLines(),
        moment.displayEmail(),
        moment.displayPhone(),
        cancelled.vatRegime(),
        cancelled.vatMention(),
        cancelled.vatRateBp(),
        cancelled.vatNumber(),
        moment.chequePayee(),
        moment.acceptedModes(),
        false,
        null,
        null,
        null);
  }

  // ---- écriture

  /** Émet un avoir sur une facture émise du praticien et le répond (forme {@code Invoice}). */
  @Transactional
  public InvoiceDto create(UUID invoiceId, CreateCreditNoteRequest request) {
    CurrentPractitioner me = me();
    throwIfAny(requestProblems(request));

    Invoice invoice =
        invoices.findForUpdate(invoiceId, me.id()).orElseThrow(BillingException::invoiceNotFound);
    if (invoice.isDraft()) {
      throw BillingException.invoiceNotIssued();
    }
    if (!Invoice.KIND_INVOICE.equals(invoice.getKind())) {
      throw BillingException.creditNoteNotCreditable();
    }
    if (Invoice.VOID.equals(invoice.getStatus())) {
      throw BillingException.invoiceVoid();
    }

    List<InvoiceLine> rows = lines.findByInvoiceIdOrderByPosition(invoice.getId());
    Set<UUID> credited =
        rows.isEmpty()
            ? Set.of()
            : new HashSet<>(lines.creditedAmong(rows.stream().map(InvoiceLine::getId).toList()));
    List<InvoiceLine> remaining = rows.stream().filter(l -> !credited.contains(l.getId())).toList();
    List<InvoiceLine> selected;
    if (SCOPE_FULL.equals(request.scope())) {
      selected = remaining;
    } else {
      Map<UUID, InvoiceLine> byId =
          rows.stream().collect(Collectors.toMap(InvoiceLine::getId, Function.identity()));
      List<FieldProblem> problems = new ArrayList<>();
      List<UUID> ids = request.lineIds();
      for (int i = 0; i < ids.size(); i++) {
        if (!byId.containsKey(ids.get(i))) {
          problems.add(new FieldProblem("lineIds[" + i + "]", "INVALID_VALUE"));
        }
      }
      throwIfAny(problems);
      for (UUID id : ids) {
        if (credited.contains(id)) {
          throw BillingException.lineAlreadyCredited(id);
        }
      }
      Set<UUID> wanted = new HashSet<>(ids);
      selected = rows.stream().filter(l -> wanted.contains(l.getId())).toList();
    }

    BillingIssuer original = BillingIssuer.fromSnapshot(invoice.getIssuerSnapshot());
    long previousVat = 0L;
    for (Invoice previous : invoices.findCreditNotes(invoice.getId(), me.id())) {
      previousVat = Math.addExact(previousVat, Math.negateExact(previous.getVatCents()));
    }
    long selectedSubtotal = 0L;
    for (InvoiceLine l : selected) {
      selectedSubtotal = Math.addExact(selectedSubtotal, l.getAmountCents());
    }
    CreditNoteAmounts amounts =
        CreditNoteAmounts.of(
            invoice.getVatCents(),
            invoice.getTotalCents(),
            invoice.getPaidCents(),
            invoice.getCreditedCents(),
            previousVat,
            selectedSubtotal,
            !selected.isEmpty() && selected.size() == remaining.size(),
            original.vatRegime(),
            original.vatRateBp());
    if (amounts == null || selected.isEmpty()) {
      throw BillingException.invalidField("lineIds", "INVALID_VALUE");
    }

    settingsRows.lockSettings(me.id());
    BillingIssuer moment = settings.issuerOfTheMoment(me);
    BillingIssuer issuer = creditNoteIssuer(moment, original);
    String prefix =
        settingsRows
            .findById(me.id())
            .map(BillingSettings::getCreditNotePrefix)
            .orElse(BillingNumbering.DEFAULT_CREDIT_NOTE_PREFIX);
    LocalDate today = today();
    int year = BillingNumbering.yearOf(today);
    counters.ensureExists(me.id(), BillingNumbering.CREDIT_NOTE, year);
    BillingCounter counter =
        counters
            .findForUpdate(new BillingCounterId(me.id(), BillingNumbering.CREDIT_NOTE, year))
            .orElseThrow(() -> new IllegalStateException("compteur absent après sa création"));
    String number = BillingNumbering.next(prefix, today, counter.getLastNumber());
    if (!number.equals(request.expectedNumber().strip())) {
      throw BillingException.creditNoteNumberChanged(number);
    }
    counter.assignNext();

    OffsetDateTime now = now();
    UUID id = UUID.randomUUID();
    String key = InvoicePdfService.storageKey(id);
    Invoice note =
        invoices.saveAndFlush(
            Invoice.creditNote(
                id,
                invoice,
                number,
                today,
                BillingSettingsService.blankToNull(moment.footerNote()),
                request.reasonCode(),
                BillingSettingsService.blankToNull(request.reasonText()),
                issuer.toSnapshot(),
                amounts,
                key,
                now));
    List<InvoiceLine> noteLines = new ArrayList<>(selected.size());
    int position = 1;
    for (InvoiceLine source : selected) {
      noteLines.add(InvoiceLine.creditOf(UUID.randomUUID(), note.getId(), position++, source));
    }
    lines.saveAll(noteLines);
    invoice.credit(amounts.total(), amounts.completes(), now);

    Map<String, Object> issued = new LinkedHashMap<>();
    issued.put("number", number);
    issued.put("cancels", invoice.getNumber());
    events.save(
        new InvoiceEvent(UUID.randomUUID(), note.getId(), InvoiceEvent.ISSUED, now, issued));
    Map<String, Object> onInvoice = new LinkedHashMap<>();
    onInvoice.put("creditNoteId", note.getId().toString());
    onInvoice.put("number", number);
    events.save(
        new InvoiceEvent(
            UUID.randomUUID(), invoice.getId(), InvoiceEvent.CREDIT_NOTE_ISSUED, now, onInvoice));
    if (amounts.completes()) {
      // Une microseconde après : l'historique se lit dans l'ordre des faits.
      events.save(
          new InvoiceEvent(
              UUID.randomUUID(),
              invoice.getId(),
              InvoiceEvent.VOIDED,
              now.plus(1, ChronoUnit.MICROS),
              onInvoice));
    }

    // Séances des lignes annulées : de nouveau à facturer (G Q86), par identifiant croissant.
    Set<UUID> sessionIds =
        selected.stream()
            .map(InvoiceLine::getSessionEntryId)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(TreeSet::new));
    for (UUID sessionId : sessionIds) {
      sessions
          .findForUpdate(sessionId, me.id())
          .filter(BillableSession::isInvoiced)
          .filter(s -> invoice.getId().equals(s.getInvoiceId()))
          .ifPresent(s -> s.release(now));
    }
    invoices.flush();

    // Rendu une fois, à l'émission, avec l'instantané : un échec annule tout l'avoir.
    byte[] pdf = pdfs.renderCreditNote(note, noteLines, issuer, invoice.getNumber());
    pdfs.store(key, pdf);
    return reader.read(note, me);
  }

  private static void throwIfAny(List<FieldProblem> problems) {
    if (!problems.isEmpty()) {
      throw BillingException.invalidFields(List.copyOf(problems));
    }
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
