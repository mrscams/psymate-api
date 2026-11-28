package com.psymate.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.testsupport.SharedPostgres;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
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
 * Paiements, journal, reçu et export (M15-10, L5.4 ; G Q90, Q95) sur une vraie base (Testcontainers
 * pgvector/pgvector:pg16) : chaque route et chaque code, paiement partiel puis solde, annulation
 * qui rend le reste dû et garde la ligne, remboursement sur un avoir, totaux d'une période de
 * plusieurs pages, export sans nom par défaut, isolement entre praticiens. Factures émises et
 * avoirs sont écrits en SQL (tables du module) quand l'émission elle-même n'est pas en jeu ; les
 * paiements passent toujours par l'API. Horloge du contexte : {@link BillingTestClock} (heure
 * réelle ici ; les retards au jour de Paris sont dans {@link BillingFiguresIT}).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({SharedPostgres.class, BillingTestClock.class})
class PaymentIT {

  private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
  private static final String SIRET = "73282932000074";
  private static final DateTimeFormatter SHORT =
      DateTimeFormatter.ofPattern("dd/MM/uuuu", Locale.ROOT);

  @Autowired private MockMvc mvc;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private BillingTestClock.PinnableClock clock;

  private UUID tenant;
  private UUID alice;
  private UUID bob;
  private UUID theo;
  private LocalDate today;
  private int sequence;

  @BeforeEach
  void fixtures() {
    SecurityContextHolder.clearContext();
    clock.release();
    tenant = UUID.randomUUID();
    jdbc.update("insert into tenant (id, name) values (?, 'Cabinet paiements')", tenant);
    alice = practitioner();
    bob = practitioner();
    theo = patient(alice, "Théo B.", "Théo", "Bernard");
    today = LocalDate.now(clock.withZone(PARIS));
    sequence = 0;
  }

  @AfterEach
  void reset() {
    SecurityContextHolder.clearContext();
    clock.release();
  }

  // ---- POST /api/invoices/{id}/payments

  @Test
  void aPartialPaymentThenTheBalanceGivePartialThenPaid() throws Exception {
    settings(alice);
    service(alice, "Séance", 6000, true);
    UUID invoice = issuedThroughTheApi(alice, theo, 10_000);

    pay(alice, invoice, 4000, "cheque", today, "Chèque 1234567", "Remis en main propre")
        .andExpect(status().isCreated())
        .andExpect(jsonPath("$.id").isNotEmpty())
        .andExpect(jsonPath("$.invoiceId").value(invoice.toString()))
        .andExpect(jsonPath("$.invoiceNumber").value(number(1)))
        .andExpect(jsonPath("$.kind").value("payment"))
        .andExpect(jsonPath("$.mode").value("cheque"))
        .andExpect(jsonPath("$.amount").value(4000))
        .andExpect(jsonPath("$.receivedOn").value(today.toString()))
        .andExpect(jsonPath("$.reference").value("Chèque 1234567"))
        .andExpect(jsonPath("$.note").value("Remis en main propre"))
        .andExpect(jsonPath("$.cancelledAt").value(nullValue()));
    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("partial"))
        .andExpect(jsonPath("$.balanceDue").value(6000))
        .andExpect(jsonPath("$.paid").value(4000))
        .andExpect(jsonPath("$.lastPaymentMode").value("cheque"))
        .andExpect(jsonPath("$.payments", hasSize(1)))
        .andExpect(jsonPath("$.history[-1].kind").value("payment_recorded"))
        .andExpect(jsonPath("$.history[-1].detail.mode").value("cheque"))
        .andExpect(jsonPath("$.history[-1].detail.amount").doesNotExist());
    list(alice, "?status=partial").andExpect(jsonPath("$.items", hasSize(1)));
    perform(
            MockMvcRequestBuilders.get("/api/invoices/" + invoice + "/pdf")
                .param("variant", "receipted"),
            alice,
            null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_PAID"));

    pay(alice, invoice, 6000, "transfer", today, null, null).andExpect(status().isCreated());
    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("paid"))
        .andExpect(jsonPath("$.balanceDue").value(0))
        .andExpect(jsonPath("$.paid").value(10_000))
        .andExpect(jsonPath("$.lastPaymentMode").value("transfer"))
        .andExpect(jsonPath("$.payments", hasSize(2)));
    list(alice, "?status=paid").andExpect(jsonPath("$.items", hasSize(1)));
    assertThat(paidCents(invoice)).isEqualTo(10_000);
    perform(
            MockMvcRequestBuilders.get("/api/invoices/" + invoice + "/pdf")
                .param("variant", "receipted"),
            alice,
            null)
        .andExpect(status().isOk());
  }

  @Test
  void cancellingAPaymentGivesBackTheBalanceAndKeepsTheRow() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    UUID payment = id(pay(alice, invoice, 6000, "cash", today, null, null).andReturn());
    get(alice, invoice).andExpect(jsonPath("$.status").value("paid"));

    String cancelledAt =
        JsonPath.read(
            cancel(alice, payment)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(payment.toString()))
                .andExpect(jsonPath("$.amount").value(6000))
                .andExpect(jsonPath("$.cancelledAt").isNotEmpty())
                .andReturn()
                .getResponse()
                .getContentAsString(StandardCharsets.UTF_8),
            "$.cancelledAt");
    get(alice, invoice)
        .andExpect(jsonPath("$.status").value("due"))
        .andExpect(jsonPath("$.balanceDue").value(6000))
        .andExpect(jsonPath("$.paid").value(0))
        .andExpect(jsonPath("$.lastPaymentMode").value(nullValue()))
        .andExpect(jsonPath("$.payments", hasSize(1)))
        .andExpect(jsonPath("$.payments[0].cancelledAt").value(cancelledAt))
        .andExpect(jsonPath("$.history[-1].kind").value("payment_cancelled"))
        .andExpect(jsonPath("$.history[-1].detail.paymentId").value(payment.toString()));
    // La ligne reste, montant intact ; l'annulation est idempotente (même date, un seul événement).
    assertThat(
            jdbc.queryForObject(
                "select amount_cents from payment where id = ? and cancelled_at is not null",
                Long.class,
                payment))
        .isEqualTo(6000L);
    cancel(alice, payment)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelledAt").value(cancelledAt));
    assertThat(eventCount(invoice, "payment_cancelled")).isEqualTo(1);
    assertThat(paidCents(invoice)).isZero();
    // Le reste dû est revenu : le paiement se ressaisit.
    pay(alice, invoice, 6000, "cheque", today, null, null).andExpect(status().isCreated());
    get(alice, invoice).andExpect(jsonPath("$.status").value("paid"));
  }

  @Test
  void aPaymentOfAnInvoiceThatCarriesACreditNoteCannotBeCancelled() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    UUID kept = id(pay(alice, invoice, 3000, "cash", today, null, null).andReturn());
    UUID early = id(pay(alice, invoice, 1000, "cash", today, null, null).andReturn());
    cancel(alice, early).andExpect(status().isOk());
    UUID creditNote = creditNoteInSql(alice, theo, invoice, 2000);

    cancel(alice, kept)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("PAYMENT_NOT_CANCELLABLE"))
        .andExpect(jsonPath("$.detail").isNotEmpty());
    // Rien ne change : paiement valide, payé intact, aucun événement d'annulation de plus.
    assertThat(
            jdbc.queryForObject(
                "select cancelled_at is null from payment where id = ?", Boolean.class, kept))
        .isTrue();
    assertThat(paidCents(invoice)).isEqualTo(3000);
    assertThat(eventCount(invoice, "payment_cancelled")).isEqualTo(1);
    // Un paiement déjà annulé reste idempotent, avant ce contrôle.
    cancel(alice, early)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.cancelledAt").isNotEmpty());
    // Un remboursement de l'avoir, lui, s'annule toujours.
    UUID refund = id(pay(alice, creditNote, 2000, "transfer", today, null, null).andReturn());
    cancel(alice, refund).andExpect(status().isOk());
    assertThat(paidCents(creditNote)).isZero();
  }

  @Test
  void twoPaymentsOfTheBalanceAtOnceGiveOne201AndOne409() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try {
      List<Future<Integer>> results = new ArrayList<>();
      for (int i = 0; i < 2; i++) {
        results.add(
            pool.submit(
                () -> {
                  start.await();
                  return pay(alice, invoice, 6000, "cash", today, null, null)
                      .andReturn()
                      .getResponse()
                      .getStatus();
                }));
      }
      start.countDown();
      List<Integer> statuses = new ArrayList<>();
      for (Future<Integer> f : results) {
        statuses.add(f.get(60, TimeUnit.SECONDS));
      }
      assertThat(statuses).containsExactlyInAnyOrder(201, 409);
    } finally {
      pool.shutdownNow();
    }
    assertThat(paidCents(invoice)).isEqualTo(6000);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from payment where invoice_id = ?", Integer.class, invoice))
        .isEqualTo(1);
  }

  @Test
  void paymentCodes404And400() throws Exception {
    UUID bobs = issuedInSql(bob, patient(bob, "Léa M.", "Léa", "Martin"), 6000, today);
    pay(alice, bobs, 1000, "cash", today, null, null)
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_FOUND"));
    pay(alice, UUID.randomUUID(), 1000, "cash", today, null, null)
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_FOUND"));
    perform(
            MockMvcRequestBuilders.post("/api/invoices/pas-un-uuid/payments"),
            alice,
            body(1000, "cash", today, null, null))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    assertThat(paidCents(bobs)).isZero();
  }

  @Test
  void aDraftAVoidInvoiceAndACreditNoteWithoutRefundDueAreNotPayable() throws Exception {
    UUID draft =
        id(
            perform(
                    MockMvcRequestBuilders.post("/api/invoices"),
                    alice,
                    "{\"patientId\":\""
                        + theo
                        + "\",\"lines\":[{\"label\":\"Séance\",\"unitPrice\":6000}]}")
                .andExpect(status().isCreated())
                .andReturn());
    UUID voided = issuedInSql(alice, theo, 6000, today);
    jdbc.update("update invoice set status = 'void', voided_at = now() where id = ?", voided);
    UUID creditNote = creditNoteInSql(alice, theo, issuedInSql(alice, theo, 6000, today), 0);
    for (UUID target : List.of(draft, voided, creditNote)) {
      pay(alice, target, 1000, "cash", today, null, null)
          .andExpect(status().isConflict())
          .andExpect(jsonPath("$.code").value("INVOICE_NOT_PAYABLE"))
          .andExpect(jsonPath("$.detail").isNotEmpty());
    }
    assertThat(
            jdbc.queryForObject(
                "select count(*) from payment where practitioner_id = ?", Integer.class, alice))
        .isZero();
  }

  @Test
  void anAmountAboveTheBalanceIsRefusedWithTheBalanceAndWritesNothing() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    pay(alice, invoice, 6001, "cash", today, null, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("AMOUNT_EXCEEDS_BALANCE"))
        .andExpect(jsonPath("$.balanceDue").value(6000));
    pay(alice, invoice, 2500, "cash", today, null, null).andExpect(status().isCreated());
    pay(alice, invoice, 3501, "cash", today, null, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.balanceDue").value(3500));
    pay(alice, invoice, 3500, "cash", today, null, null).andExpect(status().isCreated());
    // Une facture soldée : plus rien n'est dû.
    pay(alice, invoice, 1, "cash", today, null, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("AMOUNT_EXCEEDS_BALANCE"))
        .andExpect(jsonPath("$.balanceDue").value(0));
    assertThat(paidCents(invoice)).isEqualTo(6000);
    assertThat(eventCount(invoice, "payment_recorded")).isEqualTo(2);
  }

  @Test
  void aModeAbsentFromTheSettingsIsRefusedButOtherIsAlwaysAccepted() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    // Réglages par défaut : virement, chèque, espèces.
    expectFieldError(
        pay(alice, invoice, 1000, "card", today, null, null), "mode", "MODE_NOT_ACCEPTED");
    pay(alice, invoice, 1000, "other", today, null, null).andExpect(status().isCreated());
    jdbc.update(
        "insert into billing_settings (practitioner_id, tenant_id, accepted_modes) values (?, ?,"
            + " cast('[\"card\"]' as jsonb))",
        alice,
        tenant);
    pay(alice, invoice, 1000, "card", today, null, null).andExpect(status().isCreated());
    expectFieldError(
        pay(alice, invoice, 1000, "cash", today, null, null), "mode", "MODE_NOT_ACCEPTED");
  }

  @Test
  void theBodyIsCheckedFieldByField() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    expectFieldError(
        pay(alice, invoice, 1000, "cash", today.plusDays(1), null, null),
        "receivedOn",
        "OUT_OF_RANGE");
    expectFieldError(pay(alice, invoice, 0, "cash", today, null, null), "amount", "OUT_OF_RANGE");
    expectFieldError(pay(alice, invoice, -5, "cash", today, null, null), "amount", "OUT_OF_RANGE");
    expectFieldError(
        raw(alice, invoice, "{\"amount\":60.5,\"mode\":\"cash\",\"receivedOn\":\"" + today + "\"}"),
        "amount",
        "INVALID_FORMAT");
    expectFieldError(
        raw(
            alice,
            invoice,
            "{\"amount\":\"6000\",\"mode\":\"cash\",\"receivedOn\":\"" + today + "\"}"),
        "amount",
        "INVALID_FORMAT");
    expectFieldError(
        raw(alice, invoice, "{\"mode\":\"cash\",\"receivedOn\":\"" + today + "\"}"),
        "amount",
        "REQUIRED");
    expectFieldError(
        pay(alice, invoice, 1000, "bitcoin", today, null, null), "mode", "INVALID_VALUE");
    expectFieldError(
        raw(alice, invoice, "{\"amount\":1000,\"receivedOn\":\"" + today + "\"}"),
        "mode",
        "REQUIRED");
    expectFieldError(
        raw(alice, invoice, "{\"amount\":1000,\"mode\":\"cash\"}"), "receivedOn", "REQUIRED");
    expectFieldError(
        raw(alice, invoice, "{\"amount\":1000,\"mode\":\"cash\",\"receivedOn\":\"28/11/2026\"}"),
        "receivedOn",
        "INVALID_FORMAT");
    expectFieldError(
        pay(alice, invoice, 1000, "cash", today, "x".repeat(121), null),
        "reference",
        "OUT_OF_RANGE");
    expectFieldError(
        pay(alice, invoice, 1000, "cash", today, null, "x".repeat(501)), "note", "OUT_OF_RANGE");
    expectFieldError(
        raw(
            alice,
            invoice,
            "{\"amount\":1000,\"mode\":\"cash\",\"receivedOn\":\""
                + today
                + "\",\"kind\":\"refund\"}"),
        "kind",
        "UNKNOWN_FIELD");
    assertThat(paidCents(invoice)).isZero();
  }

  @Test
  void aRefundOnACreditNoteIsCappedByTheRefundStillDue() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    UUID creditNote = creditNoteInSql(alice, theo, invoice, 3000);
    // Un remboursement n'est pas soumis aux modes acceptés (carte absente des réglages).
    UUID refund =
        id(
            pay(alice, creditNote, 2000, "card", today, null, null)
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("refund"))
                .andExpect(jsonPath("$.invoiceId").value(creditNote.toString()))
                .andExpect(jsonPath("$.invoiceNumber").value("AV-" + today.getYear() + "-0001"))
                .andReturn());
    assertThat(paidCents(creditNote)).isEqualTo(2000);
    assertThat(paidCents(invoice)).isZero();
    pay(alice, creditNote, 1500, "transfer", today, null, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("AMOUNT_EXCEEDS_BALANCE"))
        .andExpect(jsonPath("$.refundDue").value(1000));
    // L'annulation rend le remboursement dû restant : refund_due_cents − remboursements valides.
    cancel(alice, refund).andExpect(status().isOk());
    assertThat(paidCents(creditNote)).isZero();
    pay(alice, creditNote, 3000, "transfer", today, null, null).andExpect(status().isCreated());
    pay(alice, creditNote, 1, "transfer", today, null, null)
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.refundDue").value(0));
    expectFieldError(
        pay(alice, creditNote, 1, "transfer", today.plusDays(1), null, null),
        "receivedOn",
        "OUT_OF_RANGE");
  }

  // ---- POST /api/payments/{id}/cancel, GET /api/payments/{id}/receipt : 404 et 400

  @Test
  void cancelAndReceiptAnswer404ForAnotherPractitionerOrAnUnknownPayment() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    UUID payment = id(pay(alice, invoice, 6000, "cash", today, null, null).andReturn());
    for (UUID target : List.of(payment, UUID.randomUUID())) {
      cancel(bob, target)
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
      receipt(bob, target)
          .andExpect(status().isNotFound())
          .andExpect(jsonPath("$.code").value("PAYMENT_NOT_FOUND"));
    }
    perform(MockMvcRequestBuilders.post("/api/payments/pas-un-uuid/cancel"), alice, null)
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    perform(MockMvcRequestBuilders.get("/api/payments/pas-un-uuid/receipt"), alice, null)
        .andExpect(status().isBadRequest());
    assertThat(paidCents(invoice)).isEqualTo(6000);
  }

  // ---- GET /api/payments

  @Test
  void theTotalsOfAPeriodOverSeveralPagesAreThoseOfTheWholePeriod() throws Exception {
    UUID first = issuedInSql(alice, theo, 10_000, today.minusDays(30));
    UUID second = issuedInSql(alice, theo, 10_000, today.minusDays(30));
    UUID third = issuedInSql(alice, theo, 10_000, today.minusDays(30));
    UUID creditNote = creditNoteInSql(alice, theo, third, 1000);
    UUID p1 = id(pay(alice, first, 3000, "cheque", today.minusDays(5), null, null).andReturn());
    UUID p2 = id(pay(alice, second, 2000, "transfer", today.minusDays(4), null, null).andReturn());
    UUID p3 = id(pay(alice, third, 10_000, "cash", today.minusDays(3), null, null).andReturn());
    UUID p4 = id(pay(alice, first, 5000, "cheque", today.minusDays(2), null, null).andReturn());
    UUID r1 =
        id(pay(alice, creditNote, 1000, "transfer", today.minusDays(1), null, null).andReturn());
    pay(alice, second, 4000, "cash", today.minusDays(25), null, null)
        .andExpect(status().isCreated());
    cancel(alice, p4).andExpect(status().isOk());

    String period = "?from=" + today.minusDays(20) + "&to=" + today + "&limit=2";
    List<String> seen = new ArrayList<>();
    String cursor = null;
    int pages = 0;
    do {
      String query = period + (cursor == null ? "" : "&cursor=" + cursor);
      MvcResult page =
          journal(alice, query)
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.totals.amount").value(14_000))
              .andExpect(jsonPath("$.totals.paymentCount").value(3))
              .andExpect(jsonPath("$.totals.refundCount").value(1))
              .andExpect(jsonPath("$.totals.byMode", hasSize(3)))
              .andExpect(jsonPath("$.totals.byMode[0].mode").value("transfer"))
              .andExpect(jsonPath("$.totals.byMode[0].amount").value(1000))
              .andExpect(jsonPath("$.totals.byMode[1].mode").value("cheque"))
              .andExpect(jsonPath("$.totals.byMode[1].amount").value(3000))
              .andExpect(jsonPath("$.totals.byMode[2].mode").value("cash"))
              .andExpect(jsonPath("$.totals.byMode[2].amount").value(10_000))
              .andReturn();
      String json = page.getResponse().getContentAsString(StandardCharsets.UTF_8);
      seen.addAll(JsonPath.read(json, "$.items[*].id"));
      cursor = JsonPath.read(json, "$.nextCursor");
      pages++;
    } while (cursor != null);
    assertThat(pages).isEqualTo(3);
    // Date de réception décroissante ; le paiement annulé reste dans la liste, hors des totaux.
    assertThat(seen)
        .containsExactly(r1.toString(), p4.toString(), p3.toString(), p2.toString(), p1.toString());

    journal(alice, period.replace("&limit=2", ""))
        .andExpect(jsonPath("$.items", hasSize(5)))
        .andExpect(jsonPath("$.nextCursor").value(nullValue()))
        .andExpect(jsonPath("$.items[0].kind").value("refund"))
        .andExpect(jsonPath("$.items[0].invoiceNumber").value("AV-" + today.getYear() + "-0001"))
        .andExpect(jsonPath("$.items[0].partial").value(false))
        .andExpect(jsonPath("$.items[1].cancelledAt").isNotEmpty())
        .andExpect(jsonPath("$.items[2].partial").value(false))
        .andExpect(jsonPath("$.items[4].id").value(p1.toString()))
        .andExpect(jsonPath("$.items[4].partial").value(true))
        .andExpect(jsonPath("$.items[4].patient.id").value(theo.toString()))
        .andExpect(jsonPath("$.items[4].patient.displayName").value("Théo B."))
        .andExpect(jsonPath("$.items[4].invoiceNumber").isNotEmpty());

    // Filtre de mode : liste et totaux suivent le filtre.
    journal(alice, "?from=" + today.minusDays(20) + "&to=" + today + "&mode=cheque")
        .andExpect(jsonPath("$.items", hasSize(2)))
        .andExpect(jsonPath("$.totals.amount").value(3000))
        .andExpect(jsonPath("$.totals.paymentCount").value(1))
        .andExpect(jsonPath("$.totals.byMode", hasSize(1)))
        .andExpect(jsonPath("$.totals.byMode[0].mode").value("cheque"));
    // Sans période : tout, paiement d'avant compris.
    journal(alice, "")
        .andExpect(jsonPath("$.items", hasSize(6)))
        .andExpect(jsonPath("$.totals.amount").value(18_000));
  }

  @Test
  void journalParametersAreValidated() throws Exception {
    expectFieldError(journal(alice, "?mode=bitcoin"), "mode", "INVALID_VALUE");
    expectFieldError(
        journal(alice, "?from=" + today + "&to=" + today.minusDays(1)), "to", "OUT_OF_RANGE");
    expectFieldError(journal(alice, "?limit=0"), "limit", "OUT_OF_RANGE");
    expectFieldError(journal(alice, "?limit=101"), "limit", "OUT_OF_RANGE");
    expectFieldError(journal(alice, "?limit=dix"), "limit", "INVALID_FORMAT");
    expectFieldError(journal(alice, "?cursor=pas-un-curseur"), "cursor", "INVALID_FORMAT");
    expectFieldError(journal(alice, "?from=28-11-2026"), "from", "INVALID_FORMAT");
    expectFieldError(journal(alice, "?to=hier"), "to", "INVALID_FORMAT");
  }

  // ---- GET /api/payments/{id}/receipt

  @Test
  void theReceiptIsAFrenchPdfWithTheNumberAmountAndModeAndWithoutTheNote() throws Exception {
    settings(alice);
    service(alice, "Séance", 6000, true);
    UUID invoice = issuedThroughTheApi(alice, theo, 10_000);
    UUID payment =
        id(
            pay(alice, invoice, 6000, "cheque", today, "Chèque 7654321", "Note très privée")
                .andReturn());
    MvcResult result =
        mvc.perform(
                MockMvcRequestBuilders.get("/api/payments/" + payment + "/receipt")
                    .header("Accept-Language", "ar")
                    .with(as(alice)))
            .andExpect(status().isOk())
            .andExpect(content().contentType(MediaType.APPLICATION_PDF))
            .andExpect(
                header()
                    .string(
                        "Content-Disposition",
                        containsString("recu-" + number(1) + "-" + today + ".pdf")))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn();
    String text = pdfText(result.getResponse().getContentAsByteArray());
    assertThat(text)
        .contains("Reçu la somme de 60,00 € par chèque le " + SHORT.format(today))
        .contains("Facture N° " + number(1))
        .contains("Dr Facturation")
        .contains("Théo Bernard")
        .contains("60,00 €")
        .contains("Chèque")
        .contains("Chèque 7654321")
        .contains("Total de la facture")
        .contains("100,00 €")
        .contains("Reste à régler à ce jour")
        .contains("40,00 €")
        .doesNotContain("Note très privée")
        .doesNotContain("Annulé");

    cancel(alice, payment).andExpect(status().isOk());
    assertThat(
            pdfText(
                receipt(alice, payment)
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsByteArray()))
        .contains("Annulé")
        .contains("Paiement annulé le " + SHORT.format(today));
  }

  // ---- GET /api/payments/export

  @Test
  void theDefaultExportContainsNoNameAndFullNameAddsIt() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 10_000, today.minusDays(10));
    String number =
        jdbc.queryForObject("select number from invoice where id = ?", String.class, invoice);
    UUID creditNote = creditNoteInSql(alice, theo, issuedInSql(alice, theo, 3000, today), 500);
    pay(alice, invoice, 6000, "cheque", today.minusDays(2), "Chèque 1234567", "privé")
        .andExpect(status().isCreated());
    pay(alice, creditNote, 500, "transfer", today.minusDays(1), null, null)
        .andExpect(status().isCreated());
    UUID cancelled = id(pay(alice, invoice, 4000, "cash", today, null, null).andReturn());
    cancel(alice, cancelled).andExpect(status().isOk());

    String period = "?from=" + today.minusDays(30) + "&to=" + today;
    MvcResult csv =
        export(alice, period)
            .andExpect(status().isOk())
            .andExpect(header().string("Content-Type", containsString("text/csv")))
            .andExpect(
                header()
                    .string(
                        "Content-Disposition",
                        containsString(
                            "encaissements-" + today.minusDays(30) + "-" + today + ".csv")))
            .andReturn();
    byte[] bytes = csv.getResponse().getContentAsByteArray();
    assertThat(bytes[0]).isEqualTo((byte) 0xEF);
    assertThat(bytes[1]).isEqualTo((byte) 0xBB);
    assertThat(bytes[2]).isEqualTo((byte) 0xBF);
    String text = new String(bytes, StandardCharsets.UTF_8);
    assertThat(text)
        .isEqualTo(
            "\uFEFFDate;Numéro;Mode;Référence;Montant\r\n"
                + SHORT.format(today.minusDays(2))
                + ";"
                + number
                + ";Chèque;Chèque 1234567;60,00\r\n"
                + SHORT.format(today.minusDays(1))
                + ";AV-"
                + today.getYear()
                + "-0001;Virement;;-5,00\r\n");
    assertThat(text).doesNotContain("Théo").doesNotContain("Bernard").doesNotContain("privé");

    String named =
        new String(
            export(alice, period + "&identity=full_name")
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray(),
            StandardCharsets.UTF_8);
    assertThat(named)
        .startsWith("\uFEFFDate;Numéro;Nom;Mode;Référence;Montant\r\n")
        .contains(";" + number + ";Théo Bernard;Chèque;Chèque 1234567;60,00\r\n");

    MvcResult pdf =
        export(alice, period + "&format=pdf")
            .andExpect(status().isOk())
            .andExpect(content().contentType(MediaType.APPLICATION_PDF))
            .andExpect(header().string("Content-Disposition", containsString(".pdf")))
            .andReturn();
    String pdfText = pdfText(pdf.getResponse().getContentAsByteArray());
    assertThat(pdfText)
        .containsIgnoringCase("Journal des encaissements")
        .contains(number)
        .contains("60,00 €")
        .contains("-5,00 €")
        .contains("Total encaissé")
        .contains("55,00 €")
        .doesNotContain("Théo")
        .doesNotContain("Bernard");
    assertThat(
            pdfText(
                export(alice, period + "&format=pdf&identity=full_name")
                    .andExpect(status().isOk())
                    .andReturn()
                    .getResponse()
                    .getContentAsByteArray()))
        .contains("Théo Bernard");
  }

  @Test
  void exportParametersAreValidated() throws Exception {
    export(alice, "")
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.errors[0].field").value("from"))
        .andExpect(jsonPath("$.errors[0].code").value("REQUIRED"))
        .andExpect(jsonPath("$.errors[1].field").value("to"))
        .andExpect(jsonPath("$.errors[1].code").value("REQUIRED"));
    expectFieldError(export(alice, "?from=2026-01-01&to=2027-01-01"), "to", "OUT_OF_RANGE");
    expectFieldError(export(alice, "?from=2026-02-01&to=2026-01-01"), "to", "OUT_OF_RANGE");
    export(alice, "?from=2026-01-01&to=2026-12-31").andExpect(status().isOk());
    expectFieldError(
        export(alice, "?from=2026-01-01&to=2026-01-31&format=xlsx"), "format", "INVALID_VALUE");
    expectFieldError(
        export(alice, "?from=2026-01-01&to=2026-01-31&identity=email"),
        "identity",
        "INVALID_VALUE");
    expectFieldError(export(alice, "?from=hier&to=2026-01-31"), "from", "INVALID_FORMAT");
  }

  // ---- isolement

  @Test
  void paymentsAreIsolatedBetweenPractitioners() throws Exception {
    UUID invoice = issuedInSql(alice, theo, 6000, today);
    UUID payment = id(pay(alice, invoice, 6000, "cash", today, null, null).andReturn());
    journal(bob, "")
        .andExpect(jsonPath("$.items", hasSize(0)))
        .andExpect(jsonPath("$.totals.amount").value(0))
        .andExpect(jsonPath("$.totals.paymentCount").value(0))
        .andExpect(jsonPath("$.totals.byMode", hasSize(0)));
    journal(alice, "").andExpect(jsonPath("$.items[0].id").value(payment.toString()));
    pay(bob, invoice, 1, "cash", today, null, null).andExpect(status().isNotFound());
    cancel(bob, payment).andExpect(status().isNotFound());
    receipt(bob, payment).andExpect(status().isNotFound());
    String bobs =
        new String(
            export(bob, "?from=" + today.minusDays(1) + "&to=" + today)
                .andExpect(status().isOk())
                .andReturn()
                .getResponse()
                .getContentAsByteArray(),
            StandardCharsets.UTF_8);
    assertThat(bobs).isEqualTo("\uFEFFDate;Numéro;Mode;Référence;Montant\r\n");
    assertThat(
            jdbc.queryForObject(
                "select cancelled_at is null from payment where id = ?", Boolean.class, payment))
        .isTrue();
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
            + " display_email, display_phone, cheque_payee) values (?, ?, ?, ?, ?,"
            + " '01 00 00 00 00', 'Dr Facturation')",
        owner,
        tenant,
        SIRET,
        "12 rue des Lilas\n75011 Paris",
        "cabinet@example.test");
  }

  private void service(UUID owner, String label, int price, boolean isDefault) {
    jdbc.update(
        "insert into billing_service (id, tenant_id, practitioner_id, label, price_cents,"
            + " is_default) values (?, ?, ?, ?, ?, ?)",
        UUID.randomUUID(),
        tenant,
        owner,
        label,
        price,
        isDefault);
  }

  /** Facture émise écrite en SQL, numéro unique, échéance à réception. */
  private UUID issuedInSql(UUID owner, UUID patient, long totalCents, LocalDate issueDate) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into invoice (id, tenant_id, practitioner_id, patient_id, kind, status, number,"
            + " recipient_name, issue_date, due_term, due_on, issuer_snapshot, subtotal_cents,"
            + " total_cents, issued_at) values (?, ?, ?, ?, 'invoice', 'issued', ?,"
            + " 'Théo Bernard', ?, 'on_receipt', ?, cast('{\"name\":\"Dr Facturation\"}' as"
            + " jsonb), ?, ?, now())",
        id,
        tenant,
        owner,
        patient,
        "S-" + issueDate.getYear() + "-" + String.format(Locale.ROOT, "%04d", ++sequence),
        Date.valueOf(issueDate),
        Date.valueOf(issueDate),
        totalCents,
        totalCents);
    return id;
  }

  /**
   * Avoir émis écrit en SQL (M15-11 n'existe pas encore) : il annule {@code cancels} et doit
   * rembourser {@code refundDueCents}.
   */
  private UUID creditNoteInSql(UUID owner, UUID patient, UUID cancels, long refundDueCents) {
    UUID id = UUID.randomUUID();
    int n =
        jdbc.queryForObject(
            "select count(*) from invoice where practitioner_id = ? and kind = 'credit_note'",
            Integer.class,
            owner);
    jdbc.update(
        "insert into invoice (id, tenant_id, practitioner_id, patient_id, kind, status, number,"
            + " cancels_invoice_id, recipient_name, issue_date, due_term, issuer_snapshot,"
            + " subtotal_cents, total_cents, refund_due_cents, issued_at) values (?, ?, ?, ?,"
            + " 'credit_note', 'issued', ?, ?, 'Théo Bernard', ?, 'on_receipt',"
            + " cast('{\"name\":\"Dr Facturation\"}' as jsonb), 6000, 6000, ?, now())",
        id,
        tenant,
        owner,
        patient,
        "AV-" + today.getYear() + "-" + String.format(Locale.ROOT, "%04d", n + 1),
        cancels,
        Date.valueOf(today),
        refundDueCents);
    return id;
  }

  private long paidCents(UUID invoice) {
    return jdbc.queryForObject("select paid_cents from invoice where id = ?", Long.class, invoice);
  }

  private int eventCount(UUID invoice, String kind) {
    return jdbc.queryForObject(
        "select count(*) from invoice_event where invoice_id = ? and kind = ?",
        Integer.class,
        invoice,
        kind);
  }

  // ---- outils : HTTP

  /** Brouillon d'une ligne libre émis par l'API (numéro F-année-n, échéance à réception). */
  private UUID issuedThroughTheApi(UUID who, UUID patient, int cents) throws Exception {
    UUID draft =
        id(
            perform(
                    MockMvcRequestBuilders.post("/api/invoices"),
                    who,
                    "{\"patientId\":\""
                        + patient
                        + "\",\"lines\":[{\"label\":\"Séance de suivi\",\"unitPrice\":"
                        + cents
                        + "}]}")
                .andExpect(status().isCreated())
                .andReturn());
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

  private String number(int n) {
    return String.format(Locale.ROOT, "F-%d-%04d", today.getYear(), n);
  }

  private static String body(
      long amount, String mode, LocalDate receivedOn, String reference, String note) {
    StringBuilder sb =
        new StringBuilder("{\"amount\":")
            .append(amount)
            .append(",\"mode\":\"")
            .append(mode)
            .append("\",\"receivedOn\":\"")
            .append(receivedOn)
            .append('"');
    if (reference != null) {
      sb.append(",\"reference\":\"").append(reference).append('"');
    }
    if (note != null) {
      sb.append(",\"note\":\"").append(note).append('"');
    }
    return sb.append('}').toString();
  }

  private ResultActions pay(
      UUID who,
      UUID invoice,
      long amount,
      String mode,
      LocalDate receivedOn,
      String reference,
      String note)
      throws Exception {
    return raw(who, invoice, body(amount, mode, receivedOn, reference, note));
  }

  private ResultActions raw(UUID who, UUID invoice, String body) throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/payments"), who, body);
  }

  private ResultActions cancel(UUID who, UUID payment) throws Exception {
    return perform(MockMvcRequestBuilders.post("/api/payments/" + payment + "/cancel"), who, null);
  }

  private ResultActions receipt(UUID who, UUID payment) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/payments/" + payment + "/receipt"), who, null);
  }

  private ResultActions journal(UUID who, String query) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/payments" + query), who, null);
  }

  private ResultActions export(UUID who, String query) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/payments/export" + query), who, null);
  }

  private ResultActions get(UUID who, UUID invoice) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/invoices/" + invoice), who, null);
  }

  private ResultActions list(UUID who, String query) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/invoices" + query), who, null);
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
