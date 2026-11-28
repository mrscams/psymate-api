package com.psymate.billing.service;

import com.psymate.billing.dto.PaymentAssembler;
import com.psymate.billing.dto.PaymentJournalItemDto;
import com.psymate.billing.dto.PaymentPageDto;
import com.psymate.billing.model.BillingException;
import com.psymate.billing.model.BillingIssuer;
import com.psymate.billing.model.BillingNumbering;
import com.psymate.billing.model.InvoiceRecipients;
import com.psymate.billing.model.Payment;
import com.psymate.billing.model.PaymentCursor;
import com.psymate.billing.model.PaymentJournalRow;
import com.psymate.billing.model.PaymentTotals;
import com.psymate.billing.repository.PaymentRepository;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.patients.api.PatientBillingView;
import com.psymate.patients.api.PatientFacade;
import com.psymate.shared.i18n.ServedLanguage;
import com.psymate.shared.problem.FieldProblem;
import com.psymate.shared.problem.ProblemException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Journal des encaissements (M15-10, L5.4) : la liste par période et par mode, avec les totaux de
 * toute la période calculés en SQL ({@code PaymentNativeQueries}), et son export en téléchargement
 * direct (CSV ou PDF, un an au plus, sans nom de patient par défaut).
 *
 * <p>Le nom affiché du patient (liste) et son nom complet (export {@code full_name}) sont lus par
 * la façade des patients ({@code billingIdentities}) : billing ne lit aucune table de patients (G
 * Q85). Le fichier exporté reste en français quelle que soit la langue servie (L6.1). Ni nom, ni
 * montant journalisé.
 */
@Service
public class PaymentJournalService {

  /** Taille de page par défaut et maximale. */
  static final int DEFAULT_LIMIT = 50;

  static final int MAX_LIMIT = 100;

  /** Formats d'export. */
  public static final String CSV = "csv";

  public static final String PDF = "pdf";

  /**
   * Identité des patients dans l'export : numéro du document seulement (défaut), ou nom complet.
   */
  static final String DOCUMENT_NUMBER = "document_number";

  static final String FULL_NAME = "full_name";

  /** Marque d'ordre des octets UTF-8, en tête du CSV (lu correctement par un tableur). */
  static final String BOM = "\uFEFF";

  private static final DateTimeFormatter SHORT_DATE =
      DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT);

  private static final DateTimeFormatter LONG_DATE =
      DateTimeFormatter.ofPattern("d MMMM uuuu", ServedLanguage.FR.locale());

  /** Fichier exporté : nom, type de contenu, octets. */
  public record ExportFile(String filename, String contentType, byte[] content) {}

  private final PaymentRepository payments;
  private final PatientFacade patients;
  private final BillingSettingsService settings;
  private final InvoicePdfService pdfs;
  private final InvoicePdfRenderer renderer;
  private final BillingTexts texts;
  private final PaymentAssembler assembler;
  private final Clock clock;

  public PaymentJournalService(
      PaymentRepository payments,
      PatientFacade patients,
      BillingSettingsService settings,
      InvoicePdfService pdfs,
      InvoicePdfRenderer renderer,
      BillingTexts texts,
      PaymentAssembler assembler,
      Clock clock) {
    this.payments = payments;
    this.patients = patients;
    this.settings = settings;
    this.pdfs = pdfs;
    this.renderer = renderer;
    this.texts = texts;
    this.assembler = assembler;
    this.clock = clock;
  }

  // ---- règles pures (testées unitairement)

  /**
   * Montant d'une cellule de CSV en euros à virgule, sans séparateur de milliers ni symbole : 6000
   * → {@code 60,00}, −1250 → {@code -12,50}. Écrit à la main : aucun format dépendant d'une locale.
   */
  static String csvAmount(long cents) {
    long abs = Math.abs(cents);
    long fraction = abs % 100;
    return (cents < 0 ? "-" : "") + abs / 100 + "," + (fraction < 10 ? "0" : "") + fraction;
  }

  /**
   * Cellule de CSV : entre guillemets (doublés) si elle contient un point-virgule, un guillemet ou
   * un saut de ligne ; un texte saisi qui commence par {@code = + - @}, une tabulation ou un retour
   * chariot est préfixé d'une apostrophe, pour qu'un tableur ne l'exécute pas comme une formule.
   */
  static String csvCell(String value, boolean typedText) {
    if (value == null) {
      return "";
    }
    String v = value;
    if (typedText && !v.isEmpty() && "=+-@\t\r".indexOf(v.charAt(0)) >= 0) {
      v = "'" + v;
    }
    if (v.indexOf(';') >= 0
        || v.indexOf('"') >= 0
        || v.indexOf('\n') >= 0
        || v.indexOf('\r') >= 0) {
      return '"' + v.replace("\"", "\"\"") + '"';
    }
    return v;
  }

  /**
   * Période d'export : {@code from} et {@code to} obligatoires (REQUIRED), {@code to} ni avant
   * {@code from} ni à un an ou plus de lui (OUT_OF_RANGE : du 1er janvier au 31 décembre au plus).
   */
  static List<FieldProblem> exportPeriodProblems(LocalDate from, LocalDate to) {
    List<FieldProblem> problems = new ArrayList<>();
    if (from == null) {
      problems.add(new FieldProblem("from", "REQUIRED"));
    }
    if (to == null) {
      problems.add(new FieldProblem("to", "REQUIRED"));
    }
    if (from != null && to != null && (to.isBefore(from) || !to.isBefore(from.plusYears(1)))) {
      problems.add(new FieldProblem("to", "OUT_OF_RANGE"));
    }
    return problems;
  }

  // ---- liste

  /**
   * Une page du journal et les totaux de toute la période. 422 VALIDATION_FAILED : {@code mode}
   * INVALID_VALUE, {@code to} OUT_OF_RANGE (avant {@code from}), {@code limit} OUT_OF_RANGE, {@code
   * cursor} INVALID_FORMAT.
   */
  @Transactional(readOnly = true)
  public PaymentPageDto list(
      LocalDate from, LocalDate to, String mode, String cursor, Integer limit) {
    CurrentPractitioner me = me();
    List<FieldProblem> problems = new ArrayList<>();
    String wantedMode = BillingSettingsService.blankToNull(mode);
    if (wantedMode != null && !Payment.MODES.contains(wantedMode)) {
      problems.add(new FieldProblem("mode", "INVALID_VALUE"));
    }
    if (from != null && to != null && to.isBefore(from)) {
      problems.add(new FieldProblem("to", "OUT_OF_RANGE"));
    }
    int size = limit == null ? DEFAULT_LIMIT : limit;
    if (size < 1 || size > MAX_LIMIT) {
      problems.add(new FieldProblem("limit", "OUT_OF_RANGE"));
    }
    PaymentCursor after = null;
    if (cursor != null && !cursor.isBlank()) {
      try {
        after = PaymentCursor.decode(cursor.strip());
      } catch (IllegalArgumentException e) {
        problems.add(new FieldProblem("cursor", "INVALID_FORMAT"));
      }
    }
    if (!problems.isEmpty()) {
      throw BillingException.invalidFields(problems);
    }
    List<PaymentJournalRow> rows = payments.journal(me.id(), from, to, wantedMode, after, size);
    boolean more = rows.size() > size;
    List<PaymentJournalRow> page = more ? rows.subList(0, size) : rows;
    Map<UUID, PatientBillingView> views = ownPatients(patientIdsOf(page), me);
    List<PaymentJournalItemDto> items =
        page.stream().map(r -> assembler.toItem(r, views.get(r.patientId()))).toList();
    String next = null;
    if (more) {
      PaymentJournalRow last = page.getLast();
      next = new PaymentCursor(last.receivedOn(), last.id()).encode();
    }
    return assembler.toPage(items, next, payments.totals(me.id(), from, to, wantedMode));
  }

  // ---- export

  /**
   * Export du journal de la période, paiements annulés exclus, du plus ancien au plus récent. 422
   * VALIDATION_FAILED : {@code from}, {@code to} REQUIRED ; {@code to} OUT_OF_RANGE (avant {@code
   * from}, ou un an ou plus après) ; {@code format}, {@code identity} INVALID_VALUE. Sans {@code
   * identity=full_name}, le fichier ne contient aucun nom.
   */
  @Transactional(readOnly = true)
  public ExportFile export(LocalDate from, LocalDate to, String format, String identity) {
    CurrentPractitioner me = me();
    List<FieldProblem> problems = new ArrayList<>(exportPeriodProblems(from, to));
    String wantedFormat = BillingSettingsService.blankToNull(format);
    if (wantedFormat == null) {
      wantedFormat = CSV;
    } else if (!CSV.equals(wantedFormat) && !PDF.equals(wantedFormat)) {
      problems.add(new FieldProblem("format", "INVALID_VALUE"));
    }
    String wantedIdentity = BillingSettingsService.blankToNull(identity);
    if (wantedIdentity == null) {
      wantedIdentity = DOCUMENT_NUMBER;
    } else if (!DOCUMENT_NUMBER.equals(wantedIdentity) && !FULL_NAME.equals(wantedIdentity)) {
      problems.add(new FieldProblem("identity", "INVALID_VALUE"));
    }
    if (!problems.isEmpty()) {
      throw BillingException.invalidFields(problems);
    }
    boolean withNames = FULL_NAME.equals(wantedIdentity);
    List<PaymentJournalRow> rows = payments.exportRows(me.id(), from, to);
    Map<UUID, PatientBillingView> views =
        withNames ? ownPatients(patientIdsOf(rows), me) : Map.of();
    String base = "encaissements-" + from + "-" + to;
    if (PDF.equals(wantedFormat)) {
      PaymentTotals totals = payments.totals(me.id(), from, to, null);
      byte[] pdf =
          renderer.render(
              journalSheet(
                  settings.issuerOfTheMoment(me), from, to, rows, views, withNames, totals));
      return new ExportFile(base + ".pdf", "application/pdf", pdf);
    }
    return new ExportFile(
        base + ".csv",
        "text/csv;charset=UTF-8",
        csv(rows, views, withNames).getBytes(StandardCharsets.UTF_8));
  }

  /**
   * CSV du journal : marque d'ordre des octets, séparateur point-virgule, fins de ligne CRLF ;
   * colonnes Date (JJ/MM/AAAA), Numéro, Nom (avec {@code full_name} seulement), Mode, Référence,
   * Montant (euros à virgule, négatif pour un remboursement).
   */
  String csv(List<PaymentJournalRow> rows, Map<UUID, PatientBillingView> views, boolean withNames) {
    StringBuilder out = new StringBuilder(BOM);
    out.append(
            columns(withNames).stream()
                .map(h -> csvCell(h, false))
                .collect(Collectors.joining(";")))
        .append("\r\n");
    for (PaymentJournalRow r : rows) {
      List<String> cells = new ArrayList<>();
      cells.add(SHORT_DATE.format(r.receivedOn()));
      cells.add(csvCell(r.invoiceNumber(), true));
      if (withNames) {
        cells.add(csvCell(nameOf(views.get(r.patientId())), true));
      }
      cells.add(csvCell(capitalized(pdfs.modeLabel(r.mode())), false));
      cells.add(csvCell(r.reference(), true));
      cells.add(csvAmount(r.signedAmountCents()));
      out.append(String.join(";", cells)).append("\r\n");
    }
    return out.toString();
  }

  /** Feuille PDF du journal : mêmes colonnes que le CSV, totaux de la période, mentions. */
  PaymentJournalSheet journalSheet(
      BillingIssuer issuer,
      LocalDate from,
      LocalDate to,
      List<PaymentJournalRow> rows,
      Map<UUID, PatientBillingView> views,
      boolean withNames,
      PaymentTotals totals) {
    List<List<String>> cells = new ArrayList<>();
    for (PaymentJournalRow r : rows) {
      List<String> row = new ArrayList<>();
      row.add(SHORT_DATE.format(r.receivedOn()));
      row.add(r.invoiceNumber() == null ? "" : r.invoiceNumber());
      if (withNames) {
        row.add(nameOf(views.get(r.patientId())));
      }
      row.add(capitalized(pdfs.modeLabel(r.mode())));
      row.add(r.reference() == null ? "" : r.reference());
      row.add(InvoicePdfService.euros(r.signedAmountCents()));
      cells.add(row);
    }
    List<String> columns = columns(withNames);
    List<Boolean> numeric = new ArrayList<>();
    for (int i = 0; i < columns.size(); i++) {
      numeric.add(i == columns.size() - 1);
    }
    List<InvoiceSheet.Total> sheetTotals = new ArrayList<>();
    for (PaymentTotals.ModeAmount m : totals.byMode()) {
      sheetTotals.add(
          new InvoiceSheet.Total(
              text("journal.byMode").replace("{mode}", pdfs.modeLabel(m.mode())),
              InvoicePdfService.euros(m.amountCents()),
              false));
    }
    sheetTotals.add(
        new InvoiceSheet.Total(
            text("journal.total"), InvoicePdfService.euros(totals.amountCents()), true));
    List<String> legal = new ArrayList<>();
    legal.add(
        text("journal.count")
            .replace("{payments}", Integer.toString(totals.paymentCount()))
            .replace("{refunds}", Integer.toString(totals.refundCount())));
    if (rows.isEmpty()) {
      legal.add(text("journal.empty"));
    }
    legal.add(text("journal.rules"));
    legal.add(text("journal.madeOn").replace("{date}", LONG_DATE.format(today())));
    return new PaymentJournalSheet(
        issuer.name() == null ? "" : issuer.name(),
        pdfs.issuerLines(issuer),
        text("journal.title"),
        text("journal.period")
            .replace("{from}", LONG_DATE.format(from))
            .replace("{to}", LONG_DATE.format(to)),
        columns,
        numeric,
        cells,
        sheetTotals,
        legal,
        InvoicePdfService.footer(issuer));
  }

  // ---- outils

  private List<String> columns(boolean withNames) {
    List<String> columns = new ArrayList<>();
    columns.add(text("journal.column.date"));
    columns.add(text("journal.column.number"));
    if (withNames) {
      columns.add(text("journal.column.name"));
    }
    columns.add(text("journal.column.mode"));
    columns.add(text("journal.column.reference"));
    columns.add(text("journal.column.amount"));
    return columns;
  }

  /** Nom complet du patient (prénom et nom, sinon nom affiché), vide s'il est inconnu. */
  private static String nameOf(PatientBillingView patient) {
    return patient == null ? "" : InvoiceRecipients.fullName(patient);
  }

  /** Première lettre en capitale : « virement » → « Virement ». */
  static String capitalized(String text) {
    if (text == null || text.isEmpty()) {
      return "";
    }
    return text.substring(0, 1).toUpperCase(Locale.ROOT) + text.substring(1);
  }

  private String text(String key) {
    return texts.pdf(key);
  }

  private static Set<UUID> patientIdsOf(Collection<PaymentJournalRow> rows) {
    return rows.stream()
        .map(PaymentJournalRow::patientId)
        .collect(Collectors.toCollection(LinkedHashSet::new));
  }

  private Map<UUID, PatientBillingView> ownPatients(Set<UUID> ids, CurrentPractitioner me) {
    return patients.billingIdentities(ids).entrySet().stream()
        .filter(e -> me.id().equals(e.getValue().ownerId()))
        .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue));
  }

  private LocalDate today() {
    return LocalDate.now(clock.withZone(BillingNumbering.ZONE));
  }

  private static CurrentPractitioner me() {
    return CurrentPractitioner.get()
        .orElseThrow(() -> new ProblemException(401, "UNAUTHENTICATED", "Session requise."));
  }
}
