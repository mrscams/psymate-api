package com.psymate.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.testsupport.SharedPostgres;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Avoirs (M15-11, L5.3 {@code credit-notes}, L5.4 remboursement ; G Q86, Q89, Q91, Q93) sur une
 * vraie base (Testcontainers pgvector/pgvector:pg16) : avoir partiel, avoir total (facture {@code
 * void}, séances à facturer), avoir au-delà du reste dû ({@code refundDue}) puis son remboursement
 * par la route des paiements, ligne déjà créditée, facture d'origine inchangée hors de ses
 * compteurs, numéro qui a changé, PDF rangé, chaque code, isolement entre praticiens. Factures
 * émises par l'API (brouillon, puis émission) ; séances à facturer écrites en SQL.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(SharedPostgres.class)
class CreditNoteIT {

  private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
  private static final String SIRET = "73282932000074";

  @Autowired private MockMvc mvc;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private Clock clock;

  private UUID tenant;
  private UUID alice;
  private UUID bob;
  private UUID theo;
  private LocalDate today;
  private int year;

  @BeforeEach
  void fixtures() {
    SecurityContextHolder.clearContext();
    tenant = UUID.randomUUID();
    jdbc.update("insert into tenant (id, name) values (?, 'Cabinet avoirs')", tenant);
    alice = practitioner();
    bob = practitioner();
    theo = patient(alice, "Théo B.", "Théo", "Bernard");
    settings(alice);
    service(alice, "Séance de suivi", 6000);
    today = LocalDate.now(clock.withZone(PARIS));
    year = today.getYear();
  }

  @AfterEach
  void clearSecurity() {
    SecurityContextHolder.clearContext();
  }

  // ---- avoir partiel, avoir total

  @Test
  void aPartialCreditNoteCancelsTheChosenLinesAndSendsTheirSessionsBackToBill() throws Exception {
    List<UUID> sessions = sessions(alice, theo, 3);
    UUID invoice = issuedWithSessions(alice, theo, sessions);
    List<String> lines = lineIds(alice, invoice);

    MvcResult created =
        creditNote(alice, invoice, lines(List.of(lines.get(1)), "session_cancelled", null, 1))
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.kind").value("credit_note"))
            .andExpect(jsonPath("$.status").value("issued"))
            .andExpect(jsonPath("$.number").value(creditNumber(1)))
            .andExpect(jsonPath("$.issueDate").value(today.toString()))
            .andExpect(jsonPath("$.dueOn").value(today.toString()))
            .andExpect(jsonPath("$.overdue").value(false))
            .andExpect(jsonPath("$.cancels.id").value(invoice.toString()))
            .andExpect(jsonPath("$.cancels.number").value(invoiceNumber(1)))
            .andExpect(jsonPath("$.cancelsNumber").value(invoiceNumber(1)))
            .andExpect(jsonPath("$.reasonCode").value("session_cancelled"))
            .andExpect(jsonPath("$.reasonText").value(nullValue()))
            .andExpect(jsonPath("$.recipient.name").value("Théo Bernard"))
            .andExpect(jsonPath("$.lines", hasSize(1)))
            .andExpect(jsonPath("$.lines[0].position").value(1))
            .andExpect(jsonPath("$.lines[0].quantity").value(1))
            .andExpect(jsonPath("$.lines[0].unitPrice").value(-6000))
            .andExpect(jsonPath("$.lines[0].amount").value(-6000))
            .andExpect(jsonPath("$.lines[0].sessionEntryId").value(sessions.get(1).toString()))
            .andExpect(jsonPath("$.lines[0].credited").value(false))
            .andExpect(jsonPath("$.subtotal").value(-6000))
            .andExpect(jsonPath("$.vat").value(0))
            .andExpect(jsonPath("$.total").value(-6000))
            .andExpect(jsonPath("$.balanceDue").value(0))
            .andExpect(jsonPath("$.paid").value(0))
            .andExpect(jsonPath("$.credited").value(0))
            .andExpect(jsonPath("$.refundDue").value(0))
            .andExpect(jsonPath("$.nextNumberPreview").value(nullValue()))
            .andExpect(jsonPath("$.issuer.siret").value(SIRET))
            .andExpect(jsonPath("$.issuer.bankDetailsShown").value(false))
            .andExpect(jsonPath("$.history", hasSize(1)))
            .andExpect(jsonPath("$.history[0].kind").value("issued"))
            .andExpect(jsonPath("$.history[0].detail.number").value(creditNumber(1)))
            .andExpect(jsonPath("$.history[0].detail.cancels").value(invoiceNumber(1)))
            .andReturn();
    UUID note = id(created);
    // La ligne de l'avoir pointe vers la ligne annulée.
    assertThat(
            jdbc.queryForObject(
                "select source_line_id from invoice_line where invoice_id = ?", UUID.class, note))
        .isEqualTo(UUID.fromString(lines.get(1)));

    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("partial"))
        .andExpect(jsonPath("$.total").value(18_000))
        .andExpect(jsonPath("$.credited").value(6000))
        .andExpect(jsonPath("$.balanceDue").value(12_000))
        .andExpect(jsonPath("$.creditNoteNumber").value(creditNumber(1)))
        .andExpect(jsonPath("$.creditNotes", hasSize(1)))
        .andExpect(jsonPath("$.creditNotes[0].id").value(note.toString()))
        .andExpect(jsonPath("$.creditNotes[0].number").value(creditNumber(1)))
        .andExpect(jsonPath("$.creditNotes[0].total").value(-6000))
        .andExpect(jsonPath("$.lines[0].credited").value(false))
        .andExpect(jsonPath("$.lines[1].credited").value(true))
        .andExpect(jsonPath("$.lines[2].credited").value(false))
        .andExpect(jsonPath("$.history[-1].kind").value("credit_note_issued"))
        .andExpect(jsonPath("$.history[-1].detail.creditNoteId").value(note.toString()))
        .andExpect(jsonPath("$.history[-1].detail.number").value(creditNumber(1)));
    assertThat(state(sessions.get(0))).isEqualTo("invoiced");
    assertThat(state(sessions.get(1))).isEqualTo("pending");
    assertThat(invoiceOf(sessions.get(1))).isNull();
    assertThat(state(sessions.get(2))).isEqualTo("invoiced");
    assertThat(counter(alice, "credit_note")).isEqualTo(1);
    // Liste : l'avoir (total négatif) et la facture en partie créditée.
    list(alice, "?kind=credit_note")
        .andExpect(jsonPath("$.items", hasSize(1)))
        .andExpect(jsonPath("$.items[0].status").value("issued"))
        .andExpect(jsonPath("$.items[0].total").value(-6000))
        .andExpect(jsonPath("$.items[0].balanceDue").value(0))
        .andExpect(jsonPath("$.items[0].cancelsNumber").value(invoiceNumber(1)))
        .andExpect(jsonPath("$.items[0].subject.sessionCount").value(1));
    // Le numéro suivant de la suite des avoirs a avancé.
    perform(MockMvcRequestBuilders.get("/api/me/billing-settings"), alice, null)
        .andExpect(jsonPath("$.numbering.nextCreditNoteNumber").value(creditNumber(2)))
        .andExpect(jsonPath("$.numbering.locked").value(true));
    // Lecture par numéro.
    perform(MockMvcRequestBuilders.get("/api/invoices/by-number/" + creditNumber(1)), alice, null)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.id").value(note.toString()));
  }

  @Test
  void aFullCreditNoteVoidsTheInvoiceAndSendsEverySessionBack() throws Exception {
    List<UUID> sessions = sessions(alice, theo, 3);
    UUID invoice = issuedWithSessions(alice, theo, sessions);
    List<String> lines = lineIds(alice, invoice);
    creditNote(alice, invoice, lines(List.of(lines.get(0)), "wrong_amount", null, 1))
        .andExpect(status().isCreated());

    // Portée full : les lignes encore non créditées seulement.
    UUID note =
        id(
            creditNote(alice, invoice, full("other", "Prise en charge par un tiers", 2))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.number").value(creditNumber(2)))
                .andExpect(jsonPath("$.reasonCode").value("other"))
                .andExpect(jsonPath("$.reasonText").value("Prise en charge par un tiers"))
                .andExpect(jsonPath("$.lines", hasSize(2)))
                .andExpect(jsonPath("$.lines[0].sessionEntryId").value(sessions.get(1).toString()))
                .andExpect(jsonPath("$.lines[1].sessionEntryId").value(sessions.get(2).toString()))
                .andExpect(jsonPath("$.total").value(-12_000))
                .andExpect(jsonPath("$.refundDue").value(0))
                .andReturn());

    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("void"))
        .andExpect(jsonPath("$.overdue").value(false))
        .andExpect(jsonPath("$.credited").value(18_000))
        .andExpect(jsonPath("$.balanceDue").value(0))
        .andExpect(jsonPath("$.creditNotes", hasSize(2)))
        .andExpect(jsonPath("$.creditNoteNumber").value(creditNumber(2)))
        .andExpect(jsonPath("$.lines[0].credited").value(true))
        .andExpect(jsonPath("$.lines[1].credited").value(true))
        .andExpect(jsonPath("$.lines[2].credited").value(true))
        .andExpect(jsonPath("$.history[-2].kind").value("credit_note_issued"))
        .andExpect(jsonPath("$.history[-1].kind").value("voided"))
        .andExpect(jsonPath("$.history[-1].detail.creditNoteId").value(note.toString()));
    assertThat(
            jdbc.queryForObject(
                "select status from invoice where id = ? and voided_at is not null",
                String.class,
                invoice))
        .isEqualTo("void");
    for (UUID session : sessions) {
      assertThat(state(session)).isEqualTo("pending");
      assertThat(invoiceOf(session)).isNull();
    }
    list(alice, "?status=void").andExpect(jsonPath("$.items", hasSize(1)));
    // Les séances reviennent à facturer et entrent dans un nouveau brouillon.
    perform(
            MockMvcRequestBuilders.post("/api/invoices"),
            alice,
            "{\"patientId\":\"" + theo + "\",\"sessionEntryIds\":[\"" + sessions.get(0) + "\"]}")
        .andExpect(status().isCreated());
  }

  @Test
  void aFullCreditNoteInOneStepVoidsTheInvoice() throws Exception {
    UUID invoice = issuedFree(alice, theo, 9000);
    creditNote(alice, invoice, full("wrong_recipient", null, 1))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.total").value(-9000))
        .andExpect(jsonPath("$.lines[0].sessionEntryId").value(nullValue()));
    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("void"))
        .andExpect(jsonPath("$.credited").value(9000));
  }

  // ---- avoir au-delà du reste dû, remboursement

  @Test
  void aCreditNoteBeyondWhatIsStillDueOwesARefundThatGoesThroughPayments() throws Exception {
    List<UUID> sessions = sessions(alice, theo, 2);
    UUID invoice = issuedWithSessions(alice, theo, sessions);
    UUID payment =
        id(pay(alice, invoice, 10_000, "cash").andExpect(status().isCreated()).andReturn());
    get(alice, invoice).andExpect(jsonPath("$.balanceDue").value(2000));

    // 60 € crédités alors qu'il ne restait que 20 € à payer : 40 € à rembourser.
    UUID note =
        id(
            creditNote(
                    alice,
                    invoice,
                    lines(List.of(lineIds(alice, invoice).get(0)), "session_cancelled", null, 1))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.total").value(-6000))
                .andExpect(jsonPath("$.refundDue").value(4000))
                .andExpect(jsonPath("$.paid").value(0))
                .andReturn());
    assertThat(
            jdbc.queryForObject(
                "select refund_due_cents from invoice where id = ?", Long.class, note))
        .isEqualTo(4000L);
    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("paid"))
        .andExpect(jsonPath("$.balanceDue").value(0))
        .andExpect(jsonPath("$.paid").value(10_000))
        .andExpect(jsonPath("$.credited").value(6000));
    // Un paiement de la facture ne s'annule plus (M15-10).
    perform(MockMvcRequestBuilders.post("/api/payments/" + payment + "/cancel"), alice, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PAYMENT_NOT_CANCELLABLE"));
    // La facture soldée ne reçoit plus rien.
    pay(alice, invoice, 100, "cash")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("AMOUNT_EXCEEDS_BALANCE"))
        .andExpect(jsonPath("$.balanceDue").value(0));

    // Remboursement par la route des paiements : nature refund, plafonné au remboursement dû.
    pay(alice, note, 5000, "transfer")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("AMOUNT_EXCEEDS_BALANCE"))
        .andExpect(jsonPath("$.refundDue").value(4000));
    UUID refund =
        id(
            pay(alice, note, 4000, "transfer")
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("refund"))
                .andExpect(jsonPath("$.invoiceId").value(note.toString()))
                .andExpect(jsonPath("$.invoiceNumber").value(creditNumber(1)))
                .andExpect(jsonPath("$.amount").value(4000))
                .andReturn());
    get(alice, note)
        .andExpect(jsonPath("$.paid").value(4000))
        .andExpect(jsonPath("$.refundDue").value(0))
        .andExpect(jsonPath("$.payments", hasSize(1)))
        .andExpect(jsonPath("$.payments[0].kind").value("refund"))
        .andExpect(jsonPath("$.history[-1].kind").value("payment_recorded"));
    pay(alice, note, 1, "transfer")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("AMOUNT_EXCEEDS_BALANCE"))
        .andExpect(jsonPath("$.refundDue").value(0));
    // Le remboursement s'annule ; le remboursement dû revient.
    perform(MockMvcRequestBuilders.post("/api/payments/" + refund + "/cancel"), alice, null)
        .andExpect(status().isOk());
    get(alice, note).andExpect(jsonPath("$.refundDue").value(4000));
    // Journal : le remboursement figure avec sa nature.
    perform(MockMvcRequestBuilders.get("/api/payments?from=" + today), alice, null)
        .andExpect(jsonPath("$.items[?(@.kind == 'refund')]", hasSize(1)));
  }

  @Test
  void aCreditNoteOnAnUnpaidInvoiceOwesNoRefundAndCannotBePaid() throws Exception {
    UUID invoice = issuedFree(alice, theo, 6000);
    UUID note =
        id(
            creditNote(alice, invoice, full("session_cancelled", null, 1))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.refundDue").value(0))
                .andReturn());
    pay(alice, note, 100, "transfer")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_PAYABLE"));
    pay(alice, invoice, 100, "cash")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_PAYABLE"));
  }

  // ---- ligne déjà créditée

  @Test
  void aLineAlreadyCreditedAnswers409() throws Exception {
    UUID invoice = issuedWithSessions(alice, theo, sessions(alice, theo, 2));
    List<String> lines = lineIds(alice, invoice);
    creditNote(alice, invoice, lines(List.of(lines.get(0)), "session_cancelled", null, 1))
        .andExpect(status().isCreated());

    creditNote(alice, invoice, lines(lines, "session_cancelled", null, 2))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("LINE_ALREADY_CREDITED"))
        .andExpect(jsonPath("$.lineId").value(lines.get(0)))
        .andExpect(jsonPath("$.detail").isNotEmpty());
    // Rien n'est émis : ni avoir, ni numéro.
    assertThat(creditNoteCount(alice)).isEqualTo(1);
    assertThat(counter(alice, "credit_note")).isEqualTo(1);
  }

  // ---- la facture d'origine ne change que par ses compteurs

  @Test
  void theOriginalInvoiceNeverChangesOutsideItsCounters() throws Exception {
    List<UUID> sessions = sessions(alice, theo, 2);
    UUID invoice = issuedWithSessions(alice, theo, sessions);
    pay(alice, invoice, 3000, "cheque").andExpect(status().isCreated());
    Map<String, Object> before = row(invoice);
    List<Map<String, Object>> linesBefore = lineRows(invoice);
    String pdfBefore = pdfHash(invoice);

    creditNote(
            alice, invoice, lines(List.of(lineIds(alice, invoice).get(1)), "wrong_amount", null, 1))
        .andExpect(status().isCreated());
    Map<String, Object> afterPartial = row(invoice);
    assertThat(withoutCounters(afterPartial)).isEqualTo(withoutCounters(before));
    assertThat(afterPartial.get("credited_cents")).isEqualTo(6000L);
    assertThat(afterPartial.get("status")).isEqualTo("issued");
    assertThat(afterPartial.get("voided_at")).isNull();

    creditNote(alice, invoice, full("session_cancelled", null, 2)).andExpect(status().isCreated());
    Map<String, Object> afterFull = row(invoice);
    assertThat(withoutCounters(afterFull)).isEqualTo(withoutCounters(before));
    assertThat(afterFull.get("credited_cents")).isEqualTo(12_000L);
    assertThat(afterFull.get("status")).isEqualTo("void");
    assertThat(afterFull.get("voided_at")).isNotNull();
    assertThat(lineRows(invoice)).isEqualTo(linesBefore);
    // Le PDF rangé de la facture ne change pas non plus.
    assertThat(pdfHash(invoice)).isEqualTo(pdfBefore);
  }

  // ---- numérotation

  @Test
  void aChangedNumberAnswers409WithTheNextOneAndWritesNothing() throws Exception {
    List<UUID> sessions = sessions(alice, theo, 1);
    UUID invoice = issuedWithSessions(alice, theo, sessions);
    Map<String, Object> before = row(invoice);

    creditNote(alice, invoice, full("session_cancelled", null, 7))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("CREDIT_NOTE_NUMBER_CHANGED"))
        .andExpect(jsonPath("$.nextNumber").value(creditNumber(1)));
    assertThat(creditNoteCount(alice)).isZero();
    assertThat(counter(alice, "credit_note")).isZero();
    assertThat(row(invoice)).isEqualTo(before);
    assertThat(state(sessions.get(0))).isEqualTo("invoiced");

    // Avec un préfixe choisi dans les réglages.
    jdbc.update(
        "update billing_settings set credit_note_prefix = 'AVR' where practitioner_id = ?", alice);
    String expected = String.format(Locale.ROOT, "AVR-%d-%04d", year, 1);
    creditNote(alice, invoice, body("full", null, "session_cancelled", null, expected))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.number").value(expected));
  }

  // ---- PDF

  @Test
  void theCreditNotePdfIsRenderedOnceAtIssueAndStored() throws Exception {
    UUID invoice = issuedWithSessions(alice, theo, sessions(alice, theo, 2));
    UUID note =
        id(
            creditNote(
                    alice,
                    invoice,
                    lines(
                        List.of(lineIds(alice, invoice).get(0)),
                        "session_cancelled",
                        "facturée à tort",
                        1))
                .andExpect(status().isCreated())
                .andReturn());
    assertThat(
            jdbc.queryForObject(
                "select pdf_storage_key from invoice where id = ?", String.class, note))
        .isEqualTo("billing/invoice/" + note + ".pdf");
    MvcResult pdf =
        pdf(alice, note)
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Type", "application/pdf"))
            .andExpect(
                header()
                    .string(
                        "Content-Disposition",
                        "attachment; filename=\"" + creditNumber(1) + ".pdf\""))
            .andReturn();
    String text = pdfText(pdf.getResponse().getContentAsByteArray());
    assertThat(text)
        .contains("AVOIR")
        .contains("N° " + creditNumber(1))
        .contains("Annule la facture")
        .contains(invoiceNumber(1))
        .contains("Séance annulée : facturée à tort")
        .contains("-60,00 €")
        .contains("Théo Bernard")
        .contains("TVA non applicable, article 261-4-1° du Code général des impôts")
        .doesNotContain("Règlement par");
    // Les réglages changent ensuite : le fichier rangé ne bouge pas.
    String hash = pdfHash(note);
    jdbc.update(
        "update billing_settings set address_lines = 'Ailleurs' where practitioner_id = ?", alice);
    assertThat(pdfHash(note)).isEqualTo(hash);
    pdfVariant(alice, note, "receipted")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_PAID"));
  }

  // ---- TVA

  @Test
  void creditNotesOnAVatLiableInvoiceAddUpToItsTotalExactly() throws Exception {
    jdbc.update(
        "update billing_settings set vat_regime = 'liable', vat_rate_bp = 550,"
            + " vat_number = 'FR40303265045' where practitioner_id = ?",
        alice);
    UUID invoice =
        issued(
            alice,
            "{\"patientId\":\""
                + theo
                + "\",\"lines\":[{\"label\":\"A\",\"unitPrice\":3333},"
                + "{\"label\":\"B\",\"unitPrice\":3333},{\"label\":\"C\",\"unitPrice\":3333}]}");
    get(alice, invoice)
        .andExpect(jsonPath("$.vat").value(550))
        .andExpect(jsonPath("$.total").value(10_549));
    List<String> lines = lineIds(alice, invoice);
    creditNote(alice, invoice, lines(List.of(lines.get(0)), "wrong_amount", null, 1))
        .andExpect(jsonPath("$.vat").value(-183))
        .andExpect(jsonPath("$.total").value(-3516))
        .andExpect(jsonPath("$.issuer.vatRateBp").value(550))
        .andExpect(jsonPath("$.issuer.vatNumber").value("FR40303265045"));
    // Les réglages passent en franchise : l'avoir garde la TVA de la facture.
    jdbc.update(
        "update billing_settings set vat_regime = 'franchise', vat_rate_bp = null,"
            + " vat_number = null where practitioner_id = ?",
        alice);
    creditNote(alice, invoice, lines(List.of(lines.get(1)), "wrong_amount", null, 2))
        .andExpect(jsonPath("$.vat").value(-183));
    creditNote(alice, invoice, full("wrong_amount", null, 3))
        .andExpect(jsonPath("$.subtotal").value(-3333))
        .andExpect(jsonPath("$.vat").value(-184))
        .andExpect(jsonPath("$.total").value(-3517));
    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("void"))
        .andExpect(jsonPath("$.credited").value(10_549));
  }

  // ---- codes

  @Test
  void everyCodeOfTheRoute() throws Exception {
    UUID draft =
        draft(
            alice,
            "{\"patientId\":\"" + theo + "\",\"lines\":[{\"label\":\"X\",\"unitPrice\":6000}]}");
    creditNote(alice, draft, full("session_cancelled", null, 1))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_ISSUED"))
        .andExpect(jsonPath("$.detail").isNotEmpty());

    UUID invoice = issuedWithSessions(alice, theo, sessions(alice, theo, 2));
    List<String> lines = lineIds(alice, invoice);
    // Formes du corps, avant tout verrou.
    expectFieldError(
        creditNote(alice, invoice, full("other", "  ", 1)), "reasonText", "REASON_TEXT_REQUIRED");
    expectFieldError(
        creditNote(alice, invoice, body("lines", null, "wrong_amount", null, creditNumber(1))),
        "lineIds",
        "REQUIRED");
    expectFieldError(
        creditNote(alice, invoice, body("lines", List.of(), "wrong_amount", null, creditNumber(1))),
        "lineIds",
        "OUT_OF_RANGE");
    expectFieldError(
        creditNote(
            alice,
            invoice,
            body(
                "lines",
                List.of(lines.get(0), lines.get(0)),
                "wrong_amount",
                null,
                creditNumber(1))),
        "lineIds[1]",
        "INVALID_VALUE");
    expectFieldError(
        creditNote(
            alice,
            invoice,
            body("full", List.of(lines.get(0)), "wrong_amount", null, creditNumber(1))),
        "lineIds",
        "INVALID_VALUE");
    expectFieldError(
        creditNote(alice, invoice, body("all", null, "wrong_amount", null, creditNumber(1))),
        "scope",
        "INVALID_VALUE");
    expectFieldError(
        creditNote(alice, invoice, body(null, null, "wrong_amount", null, creditNumber(1))),
        "scope",
        "REQUIRED");
    expectFieldError(
        creditNote(alice, invoice, body("full", null, "oops", null, creditNumber(1))),
        "reasonCode",
        "INVALID_VALUE");
    expectFieldError(
        creditNote(alice, invoice, body("full", null, null, null, creditNumber(1))),
        "reasonCode",
        "REQUIRED");
    expectFieldError(
        creditNote(alice, invoice, body("full", null, "other", "x".repeat(301), creditNumber(1))),
        "reasonText",
        "OUT_OF_RANGE");
    expectFieldError(
        creditNote(alice, invoice, body("full", null, "wrong_amount", null, null)),
        "expectedNumber",
        "REQUIRED");
    expectFieldError(
        creditNote(
            alice,
            invoice,
            "{\"scope\":\"full\",\"reasonCode\":\"wrong_amount\",\"expectedNumber\":\""
                + creditNumber(1)
                + "\",\"total\":1}"),
        "total",
        "UNKNOWN_FIELD");
    expectFieldError(
        creditNote(
            alice,
            invoice,
            "{\"scope\":\"lines\",\"lineIds\":[\"pas-un-uuid\"],\"reasonCode\":\"wrong_amount\",\"expectedNumber\":\""
                + creditNumber(1)
                + "\"}"),
        "lineIds[0]",
        "INVALID_FORMAT");
    expectFieldError(
        creditNote(
            alice,
            invoice,
            "{\"scope\":\"lines\",\"lineIds\":[\""
                + lines.get(0)
                + "\",null],\"reasonCode\":\"wrong_amount\",\"expectedNumber\":\""
                + creditNumber(1)
                + "\"}"),
        "lineIds[1]",
        "REQUIRED");
    // Une ligne d'une autre facture.
    UUID other = issuedFree(alice, theo, 4000);
    expectFieldError(
        creditNote(
            alice, invoice, lines(List.of(lineIds(alice, other).get(0)), "wrong_amount", null, 1)),
        "lineIds[0]",
        "INVALID_VALUE");
    // 404, 400.
    creditNote(alice, UUID.randomUUID(), full("wrong_amount", null, 1))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_FOUND"));
    perform(
            MockMvcRequestBuilders.post("/api/invoices/pas-un-uuid/credit-notes"),
            alice,
            full("wrong_amount", null, 1))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    assertThat(creditNoteCount(alice)).isZero();

    // Un avoir ne reçoit pas d'avoir ; une facture annulée non plus.
    UUID note =
        id(
            creditNote(alice, invoice, full("wrong_amount", null, 1))
                .andExpect(status().isCreated())
                .andReturn());
    creditNote(alice, note, full("wrong_amount", null, 2))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("CREDIT_NOTE_NOT_CREDITABLE"));
    creditNote(alice, invoice, full("wrong_amount", null, 2))
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_VOID"));
    // Un avoir ne se modifie pas, ne se supprime pas, ne se duplique pas.
    perform(MockMvcRequestBuilders.patch("/api/invoices/" + note), alice, "{\"footerNote\":\"x\"}")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_ISSUED"));
    perform(MockMvcRequestBuilders.delete("/api/invoices/" + note), alice, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_ISSUED"));
    perform(MockMvcRequestBuilders.post("/api/invoices/" + note + "/duplicate"), alice, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("CREDIT_NOTE_NOT_DUPLICABLE"));
  }

  @Test
  void aPartialCreditNoteMustHaveAPositiveAmountWithinTheInvoice() throws Exception {
    UUID invoice =
        issued(
            alice,
            "{\"patientId\":\""
                + theo
                + "\",\"lines\":[{\"label\":\"Séance\",\"unitPrice\":10000},"
                + "{\"label\":\"Remise\",\"unitPrice\":-2000}]}");
    List<String> lines = lineIds(alice, invoice);
    // La remise seule : montant négatif. La séance seule : 100 € sur une facture de 80 €.
    expectFieldError(
        creditNote(alice, invoice, lines(List.of(lines.get(1)), "wrong_amount", null, 1)),
        "lineIds",
        "INVALID_VALUE");
    expectFieldError(
        creditNote(alice, invoice, lines(List.of(lines.get(0)), "wrong_amount", null, 1)),
        "lineIds",
        "INVALID_VALUE");
    // Les deux ensemble (ou full) : la facture entière.
    creditNote(alice, invoice, lines(lines, "wrong_amount", null, 1))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.lines[0].amount").value(-10_000))
        .andExpect(jsonPath("$.lines[1].amount").value(2000))
        .andExpect(jsonPath("$.total").value(-8000));
    get(alice, invoice).andExpect(jsonPath("$.status").value("void"));
  }

  // ---- concurrence

  @Test
  void twoFullCreditNotesAtOnceGiveOne201AndNoSecondNumber() throws Exception {
    UUID invoice = issuedWithSessions(alice, theo, sessions(alice, theo, 2));
    List<Integer> statuses =
        concurrently(
            List.of(full("wrong_amount", null, 1), full("session_cancelled", null, 1)), invoice);
    assertThat(statuses).containsExactlyInAnyOrder(201, 409);
    assertThat(creditNoteCount(alice)).isEqualTo(1);
    assertThat(counter(alice, "credit_note")).isEqualTo(1);
    assertThat(eventCount(invoice, "credit_note_issued")).isEqualTo(1);
    assertThat(eventCount(invoice, "voided")).isEqualTo(1);
    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("void"))
        .andExpect(jsonPath("$.credited").value(12_000));
  }

  @Test
  void twoCreditNotesOnDifferentLinesAtOnceLeaveNeitherDuplicateNorGap() throws Exception {
    UUID invoice = issuedWithSessions(alice, theo, sessions(alice, theo, 3));
    List<String> lines = lineIds(alice, invoice);
    // Les deux demandes ont vu le même numéro : l'une passe, l'autre apprend le suivant.
    List<Integer> statuses =
        concurrently(
            List.of(
                lines(List.of(lines.get(0)), "wrong_amount", null, 1),
                lines(List.of(lines.get(1)), "wrong_amount", null, 1)),
            invoice);
    assertThat(statuses).containsExactlyInAnyOrder(201, 409);
    assertThat(creditNoteCount(alice)).isEqualTo(1);
    String credited =
        jdbc.queryForObject(
            "select cast(l.source_line_id as varchar) from invoice_line l join invoice i"
                + " on i.id = l.invoice_id where i.cancels_invoice_id = ?",
            String.class,
            invoice);
    String other = credited.equals(lines.get(0)) ? lines.get(1) : lines.get(0);
    creditNote(alice, invoice, lines(List.of(other), "wrong_amount", null, 2))
        .andExpect(status().isCreated());
    assertThat(
            jdbc.queryForList(
                "select number from invoice where cancels_invoice_id = ? order by number",
                String.class,
                invoice))
        .containsExactly(creditNumber(1), creditNumber(2));
    assertThat(counter(alice, "credit_note")).isEqualTo(2);
    get(alice, invoice)
        .andExpect(jsonPath("$.credited").value(12_000))
        .andExpect(jsonPath("$.status").value("partial"));
  }

  /** Lance les corps en même temps sur la facture et rend les statuts HTTP. */
  private List<Integer> concurrently(List<String> bodies, UUID invoice) throws Exception {
    java.util.concurrent.CountDownLatch start = new java.util.concurrent.CountDownLatch(1);
    java.util.concurrent.ExecutorService pool =
        java.util.concurrent.Executors.newFixedThreadPool(bodies.size());
    try {
      List<java.util.concurrent.Future<Integer>> results = new ArrayList<>();
      for (String body : bodies) {
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return creditNote(alice, invoice, body).andReturn().getResponse().getStatus();
                }));
      }
      start.countDown();
      List<Integer> statuses = new ArrayList<>();
      for (java.util.concurrent.Future<Integer> f : results) {
        statuses.add(f.get(60, java.util.concurrent.TimeUnit.SECONDS));
      }
      return statuses;
    } finally {
      pool.shutdownNow();
    }
  }

  private int eventCount(UUID invoice, String kind) {
    return jdbc.queryForObject(
        "select count(*) from invoice_event where invoice_id = ? and kind = ?",
        Integer.class,
        invoice,
        kind);
  }

  // ---- isolement

  @Test
  void anotherPractitionerCannotCreditAnInvoiceAndHasItsOwnSeries() throws Exception {
    UUID invoice = issuedWithSessions(alice, theo, sessions(alice, theo, 1));
    creditNote(bob, invoice, full("wrong_amount", null, 1))
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_FOUND"));
    UUID note =
        id(
            creditNote(alice, invoice, full("wrong_amount", null, 1))
                .andExpect(status().isCreated())
                .andReturn());
    get(bob, note).andExpect(status().isNotFound());
    pdf(bob, note).andExpect(status().isNotFound());
    pay(bob, note, 100, "cash").andExpect(status().isNotFound());

    settings(bob);
    service(bob, "Séance", 5000);
    UUID nora = patient(bob, "Nora K.", "Nora", "Khalil");
    UUID bobs = issuedFree(bob, nora, 5000);
    creditNote(bob, bobs, full("wrong_amount", null, 1))
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.number").value(creditNumber(1)));
    assertThat(counter(alice, "credit_note")).isEqualTo(1);
    assertThat(counter(bob, "credit_note")).isEqualTo(1);
  }

  // ---- outils : base

  private UUID practitioner() {
    UUID id = UUID.randomUUID();
    String email = id + "@example.test";
    jdbc.update(
        "insert into practitioner (id, tenant_id, email, email_normalized, password_hash,"
            + " first_name, last_name, display_name, profession)"
            + " values (?, ?, ?, ?, 'x', 'Test', 'Facturation', 'Dr Facturation',"
            + " 'psychologist')",
        id,
        tenant,
        email,
        email);
    return id;
  }

  private UUID patient(UUID owner, String displayName, String firstName, String lastName) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into patient (id, tenant_id, owner_id, display_name, first_name, last_name)"
            + " values (?, ?, ?, ?, ?, ?)",
        id,
        tenant,
        owner,
        displayName,
        firstName,
        lastName);
    return id;
  }

  private void settings(UUID owner) {
    jdbc.update(
        "insert into billing_settings (practitioner_id, tenant_id, siret, address_lines,"
            + " display_email) values (?, ?, ?, ?, ?)",
        owner,
        tenant,
        SIRET,
        "12 rue des Lilas\n75011 Paris",
        "cabinet@example.test");
  }

  private void service(UUID owner, String label, int price) {
    jdbc.update(
        "insert into billing_service (id, tenant_id, practitioner_id, label, price_cents,"
            + " is_default) values (?, ?, ?, ?, ?, true)",
        UUID.randomUUID(),
        tenant,
        owner,
        label,
        price);
  }

  /** Séances à facturer écrites en SQL, une par jour jusqu'à hier. */
  private List<UUID> sessions(UUID owner, UUID patient, int count) {
    List<UUID> ids = new ArrayList<>();
    for (int i = count; i >= 1; i--) {
      UUID id = UUID.randomUUID();
      jdbc.update(
          "insert into billable_session (session_entry_id, tenant_id, practitioner_id, patient_id,"
              + " occurred_on, modality, duration_min, state) values (?, ?, ?, ?, ?, 'in_person',"
              + " 50, 'pending')",
          id,
          tenant,
          owner,
          patient,
          Date.valueOf(today.minusDays(i)));
      ids.add(id);
    }
    return ids;
  }

  private String state(UUID session) {
    return jdbc.queryForObject(
        "select state from billable_session where session_entry_id = ?", String.class, session);
  }

  private UUID invoiceOf(UUID session) {
    return jdbc.queryForObject(
        "select invoice_id from billable_session where session_entry_id = ?", UUID.class, session);
  }

  private int counter(UUID owner, String kind) {
    List<Integer> values =
        jdbc.queryForList(
            "select last_number from billing_counter where practitioner_id = ? and kind = ?",
            Integer.class,
            owner,
            kind);
    return values.stream().mapToInt(Integer::intValue).sum();
  }

  private int creditNoteCount(UUID owner) {
    return jdbc.queryForObject(
        "select count(*) from invoice where practitioner_id = ? and kind = 'credit_note'",
        Integer.class,
        owner);
  }

  private Map<String, Object> row(UUID invoice) {
    return new LinkedHashMap<>(jdbc.queryForMap("select * from invoice where id = ?", invoice));
  }

  private List<Map<String, Object>> lineRows(UUID invoice) {
    return jdbc.queryForList(
        "select * from invoice_line where invoice_id = ? order by position", invoice);
  }

  /** La ligne sans ce qu'un avoir peut changer : crédité, statut, annulation, mise à jour. */
  private static Map<String, Object> withoutCounters(Map<String, Object> row) {
    Map<String, Object> kept = new LinkedHashMap<>(row);
    kept.keySet().removeAll(List.of("credited_cents", "status", "voided_at", "updated_at"));
    return kept;
  }

  /** Empreinte du PDF servi (fichier rangé). */
  private String pdfHash(UUID invoice) throws Exception {
    byte[] content = pdf(alice, invoice).andReturn().getResponse().getContentAsByteArray();
    return java.util.HexFormat.of()
        .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(content));
  }

  private String invoiceNumber(int n) {
    return String.format(Locale.ROOT, "F-%d-%04d", year, n);
  }

  private String creditNumber(int n) {
    return String.format(Locale.ROOT, "AV-%d-%04d", year, n);
  }

  // ---- outils : corps

  private String full(String reasonCode, String reasonText, int number) {
    return body("full", null, reasonCode, reasonText, creditNumber(number));
  }

  private String lines(List<String> lineIds, String reasonCode, String reasonText, int number) {
    return body("lines", lineIds, reasonCode, reasonText, creditNumber(number));
  }

  private static String body(
      String scope,
      List<String> lineIds,
      String reasonCode,
      String reasonText,
      String expectedNumber) {
    List<String> fields = new ArrayList<>();
    if (scope != null) {
      fields.add("\"scope\":\"" + scope + "\"");
    }
    if (lineIds != null) {
      fields.add(
          "\"lineIds\":["
              + lineIds.stream().map(l -> "\"" + l + "\"").collect(Collectors.joining(","))
              + "]");
    }
    if (reasonCode != null) {
      fields.add("\"reasonCode\":\"" + reasonCode + "\"");
    }
    if (reasonText != null) {
      fields.add("\"reasonText\":\"" + reasonText + "\"");
    }
    if (expectedNumber != null) {
      fields.add("\"expectedNumber\":\"" + expectedNumber + "\"");
    }
    return "{" + String.join(",", fields) + "}";
  }

  // ---- outils : HTTP

  private UUID draft(UUID who, String body) throws Exception {
    return id(
        perform(MockMvcRequestBuilders.post("/api/invoices"), who, body)
            .andExpect(status().isCreated())
            .andReturn());
  }

  /** Brouillon créé puis émis par l'API, au numéro affiché. */
  private UUID issued(UUID who, String draftBody) throws Exception {
    UUID draft = draft(who, draftBody);
    String expected =
        JsonPath.read(
            get(who, draft).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
            "$.nextNumberPreview");
    perform(
            MockMvcRequestBuilders.post("/api/invoices/" + draft + "/issue"),
            who,
            "{\"expectedNumber\":\"" + expected + "\"}")
        .andExpect(status().isOk());
    return draft;
  }

  private UUID issuedWithSessions(UUID who, UUID patient, List<UUID> sessions) throws Exception {
    return issued(
        who,
        "{\"patientId\":\""
            + patient
            + "\",\"sessionEntryIds\":["
            + sessions.stream().map(s -> "\"" + s + "\"").collect(Collectors.joining(","))
            + "]}");
  }

  private UUID issuedFree(UUID who, UUID patient, int cents) throws Exception {
    return issued(
        who,
        "{\"patientId\":\""
            + patient
            + "\",\"lines\":[{\"label\":\"Séance de suivi\",\"unitPrice\":"
            + cents
            + "}]}");
  }

  private List<String> lineIds(UUID who, UUID invoice) throws Exception {
    return JsonPath.read(
        get(who, invoice).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8),
        "$.lines[*].id");
  }

  private ResultActions creditNote(UUID who, UUID invoice, String body) throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/credit-notes"), who, body);
  }

  private ResultActions pay(UUID who, UUID invoice, long amount, String mode) throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/payments"),
        who,
        "{\"amount\":" + amount + ",\"mode\":\"" + mode + "\",\"receivedOn\":\"" + today + "\"}");
  }

  private ResultActions get(UUID who, UUID invoice) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/invoices/" + invoice), who, null);
  }

  private ResultActions list(UUID who, String query) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/invoices" + query), who, null);
  }

  private ResultActions pdf(UUID who, UUID invoice) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/invoices/" + invoice + "/pdf"), who, null);
  }

  private ResultActions pdfVariant(UUID who, UUID invoice, String variant) throws Exception {
    return perform(
        MockMvcRequestBuilders.get("/api/invoices/" + invoice + "/pdf").param("variant", variant),
        who,
        null);
  }

  private static UUID id(MvcResult result) throws Exception {
    return UUID.fromString(
        JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id"));
  }

  private static void expectFieldError(ResultActions result, String field, String code)
      throws Exception {
    result
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.errors[0].field").value(field))
        .andExpect(jsonPath("$.errors[0].code").value(code))
        .andExpect(jsonPath("$.errors[0].message").isNotEmpty());
  }

  private static String pdfText(byte[] pdf) throws Exception {
    assertThat(new String(pdf, 0, 5, StandardCharsets.ISO_8859_1)).isEqualTo("%PDF-");
    try (PDDocument doc = Loader.loadPDF(pdf)) {
      // Espaces insécables des montants ramenés à des espaces ordinaires.
      return new PDFTextStripper().getText(doc).replace(' ', ' ').replaceAll("\\s+", " ");
    }
  }

  private RequestPostProcessor as(UUID practitionerId) {
    CurrentPractitioner principal =
        new CurrentPractitioner(
            practitionerId,
            tenant,
            practitionerId + "@example.test",
            "Dr Facturation",
            "psychologist",
            "none");
    return authentication(
        UsernamePasswordAuthenticationToken.authenticated(principal, null, List.of()));
  }

  private ResultActions perform(MockHttpServletRequestBuilder builder, UUID who, String body)
      throws Exception {
    if (body != null) {
      builder
          .contentType(MediaType.APPLICATION_JSON)
          .content(body.getBytes(StandardCharsets.UTF_8));
    }
    return mvc.perform(builder.with(as(who)));
  }
}
