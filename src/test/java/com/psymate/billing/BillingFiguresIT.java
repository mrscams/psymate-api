package com.psymate.billing;

import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.testsupport.SharedPostgres;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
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
 * Chiffres de la facturation (M15-10, L5.4 {@code summary} et {@code patients/{id}/billing}) sur
 * une vraie base : encaissé du mois, restes dus, retards, séances à facturer, facturation d'un
 * patient, isolement entre praticiens. L'horloge du contexte ({@link BillingTestClock}) est
 * épinglée : le retard bascule le lendemain de l'échéance à minuit, heure de Paris, alors qu'il est
 * encore la veille en UTC.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({SharedPostgres.class, BillingTestClock.class})
class BillingFiguresIT {

  /** 15 juin 2026, midi à Paris. */
  private static final Instant MID_JUNE = Instant.parse("2026-06-15T10:00:00Z");

  private static final LocalDate JUNE_15 = LocalDate.of(2026, 6, 15);

  @Autowired private MockMvc mvc;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private BillingTestClock.PinnableClock clock;

  private UUID tenant;
  private UUID alice;
  private UUID bob;
  private UUID theo;
  private UUID lea;
  private int sequence;

  @BeforeEach
  void fixtures() {
    SecurityContextHolder.clearContext();
    clock.pin(MID_JUNE);
    tenant = UUID.randomUUID();
    jdbc.update("insert into tenant (id, name) values (?, 'Cabinet chiffres')", tenant);
    alice = practitioner();
    bob = practitioner();
    theo = patient(alice, "Théo B.", "Théo", "Bernard");
    lea = patient(alice, "Léa M.", "Léa", "Martin");
    sequence = 0;
  }

  @AfterEach
  void reset() {
    SecurityContextHolder.clearContext();
    clock.release();
  }

  // ---- GET /api/billing/summary

  @Test
  void theSummaryAddsUpTheMonthTheBalancesAndTheSessionsToBill() throws Exception {
    UUID upcoming = issuedInSql(alice, theo, 10_000, JUNE_15.minusDays(5), JUNE_15.plusDays(5));
    UUID late = issuedInSql(alice, lea, 6000, JUNE_15.minusDays(20), JUNE_15.minusDays(10));
    UUID settled = issuedInSql(alice, theo, 5000, JUNE_15.minusDays(8), JUNE_15.minusDays(8));
    UUID creditNote = creditNoteInSql(alice, theo, settled, 500);
    issuedInSql(bob, patient(bob, "Zoé K.", "Zoé", "Klein"), 9000, JUNE_15, JUNE_15.minusDays(1));
    pay(alice, settled, 5000, "cash", JUNE_15.minusDays(3)).andExpect(status().isCreated());
    pay(alice, upcoming, 4000, "cheque", JUNE_15.minusDays(1)).andExpect(status().isCreated());
    pay(alice, late, 1000, "cheque", LocalDate.of(2026, 5, 30)).andExpect(status().isCreated());
    UUID cancelled = id(pay(alice, upcoming, 1000, "cash", JUNE_15).andReturn());
    perform(MockMvcRequestBuilders.post("/api/payments/" + cancelled + "/cancel"), alice, null)
        .andExpect(status().isOk());
    pay(alice, creditNote, 500, "transfer", JUNE_15).andExpect(status().isCreated());
    // Séances à facturer : deux de Théo (tarif du patient 70 €), une de Léa sans aucun tarif ;
    // une séance écartée ne compte pas.
    jdbc.update(
        "insert into billing_patient (patient_id, tenant_id, practitioner_id, rate_cents) values"
            + " (?, ?, ?, 7000)",
        theo,
        tenant,
        alice);
    row(alice, theo, JUNE_15.minusDays(2), "pending");
    row(alice, theo, JUNE_15.minusDays(1), "pending");
    row(alice, lea, JUNE_15.minusDays(1), "pending");
    row(alice, lea, JUNE_15.minusDays(4), "dismissed");

    summary(alice)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.month").value("2026-06"))
        .andExpect(jsonPath("$.collected").value(8500))
        .andExpect(jsonPath("$.paymentCount").value(2))
        .andExpect(jsonPath("$.outstanding").value(11_000))
        .andExpect(jsonPath("$.outstandingCount").value(2))
        .andExpect(jsonPath("$.overdue").value(5000))
        .andExpect(jsonPath("$.overdueCount").value(1))
        .andExpect(jsonPath("$.oldestOverdueDays").value(10))
        .andExpect(jsonPath("$.billableCount").value(3))
        .andExpect(jsonPath("$.billableAmount").value(14_000))
        .andExpect(jsonPath("$.billableWithoutRate").value(1));

    // Isolement : les chiffres de Bob ne voient rien d'Alice.
    summary(bob)
        .andExpect(jsonPath("$.collected").value(0))
        .andExpect(jsonPath("$.paymentCount").value(0))
        .andExpect(jsonPath("$.outstanding").value(9000))
        .andExpect(jsonPath("$.outstandingCount").value(1))
        .andExpect(jsonPath("$.overdueCount").value(1))
        .andExpect(jsonPath("$.oldestOverdueDays").value(1))
        .andExpect(jsonPath("$.billableCount").value(0))
        .andExpect(jsonPath("$.billableAmount").value(0));
  }

  @Test
  void aPractitionerWithoutAnythingGetsZerosAndNoOverdueDays() throws Exception {
    summary(alice)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.month").value("2026-06"))
        .andExpect(jsonPath("$.collected").value(0))
        .andExpect(jsonPath("$.outstanding").value(0))
        .andExpect(jsonPath("$.overdueCount").value(0))
        .andExpect(jsonPath("$.oldestOverdueDays").value(nullValue()))
        .andExpect(jsonPath("$.billableWithoutRate").value(0));
  }

  @Test
  void overdueTurnsOnTheDayAfterTheDueDateAtParisMidnight() throws Exception {
    // 23 h 30 à Paris le 15 juin (21 h 30 UTC) : la facture émise ce jour, à réception, est échue
    // aujourd'hui mais pas en retard.
    clock.pin(Instant.parse("2026-06-15T21:30:00Z"));
    settings(alice);
    UUID invoice =
        id(
            perform(
                    MockMvcRequestBuilders.post("/api/invoices"),
                    alice,
                    "{\"patientId\":\""
                        + theo
                        + "\",\"lines\":[{\"label\":\"Séance\",\"unitPrice\":6000}]}")
                .andExpect(status().isCreated())
                .andReturn());
    perform(
            MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/issue"),
            alice,
            "{\"expectedNumber\":\"F-2026-0001\"}")
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.dueOn").value("2026-06-15"))
        .andExpect(jsonPath("$.overdue").value(false));
    summary(alice).andExpect(jsonPath("$.overdueCount").value(0));
    perform(MockMvcRequestBuilders.get("/api/invoices?overdue=true"), alice, null)
        .andExpect(jsonPath("$.items", hasSize(0)));

    // 0 h 30 à Paris le 16 juin, encore le 15 en UTC : en retard d'un jour.
    clock.pin(Instant.parse("2026-06-15T22:30:00Z"));
    perform(MockMvcRequestBuilders.get("/api/invoices/" + invoice), alice, null)
        .andExpect(jsonPath("$.overdue").value(true))
        .andExpect(jsonPath("$.overdueDays").value(1));
    perform(MockMvcRequestBuilders.get("/api/invoices?overdue=true"), alice, null)
        .andExpect(jsonPath("$.items", hasSize(1)));
    summary(alice)
        .andExpect(jsonPath("$.overdue").value(6000))
        .andExpect(jsonPath("$.overdueCount").value(1))
        .andExpect(jsonPath("$.oldestOverdueDays").value(1));
    patientBilling(alice, theo).andExpect(jsonPath("$.nextDueOn").value("2026-06-15"));

    // Réglée : plus en retard.
    pay(alice, invoice, 6000, "cash", LocalDate.of(2026, 6, 16)).andExpect(status().isCreated());
    summary(alice)
        .andExpect(jsonPath("$.overdueCount").value(0))
        .andExpect(jsonPath("$.oldestOverdueDays").value(nullValue()));
  }

  // ---- GET /api/patients/{id}/billing

  @Test
  void patientBillingTellsTheBalanceTheNextDueDateTheRateAndTheRecipient() throws Exception {
    jdbc.update(
        "insert into billing_patient (patient_id, tenant_id, practitioner_id, rate_cents,"
            + " address_lines, third_party_name, third_party_address) values (?, ?, ?, 7000,"
            + " '3 rue du Port', 'Mutuelle des Lilas', '1 place de la Mairie')",
        theo,
        tenant,
        alice);
    issuedInSql(alice, theo, 6000, JUNE_15.minusDays(1), JUNE_15.plusDays(10));
    UUID older = issuedInSql(alice, theo, 4000, JUNE_15.minusDays(20), JUNE_15.minusDays(5));
    UUID paid = issuedInSql(alice, theo, 3000, JUNE_15.minusDays(30), JUNE_15.minusDays(30));
    issuedInSql(alice, lea, 9000, JUNE_15.minusDays(30), JUNE_15.minusDays(30));
    pay(alice, older, 1000, "cash", JUNE_15).andExpect(status().isCreated());
    pay(alice, paid, 3000, "cash", JUNE_15).andExpect(status().isCreated());
    perform(
            MockMvcRequestBuilders.post("/api/invoices"),
            alice,
            "{\"patientId\":\""
                + theo
                + "\",\"lines\":[{\"label\":\"Séance\",\"unitPrice\":8000}]}")
        .andExpect(status().isCreated());
    row(alice, theo, JUNE_15.minusDays(1), "pending");

    patientBilling(alice, theo)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.patient.id").value(theo.toString()))
        .andExpect(jsonPath("$.patient.displayName").value("Théo B."))
        .andExpect(jsonPath("$.patient.archived").value(false))
        .andExpect(jsonPath("$.balanceDue").value(9000))
        .andExpect(jsonPath("$.dueInvoiceCount").value(2))
        .andExpect(jsonPath("$.nextDueOn").value(JUNE_15.minusDays(5).toString()))
        .andExpect(jsonPath("$.billableCount").value(1))
        .andExpect(jsonPath("$.rate").value(7000))
        .andExpect(jsonPath("$.rateSource").value("patient"))
        .andExpect(jsonPath("$.recipient.name").value("Mutuelle des Lilas"))
        .andExpect(jsonPath("$.recipient.addressLines").value("1 place de la Mairie"));

    // Sans tarif du patient : prix de la prestation par défaut ; destinataire : le patient.
    service(alice, "Séance individuelle", 6000, true);
    UUID sam = patient(alice, "Sam", null, null);
    patientBilling(alice, sam)
        .andExpect(jsonPath("$.balanceDue").value(0))
        .andExpect(jsonPath("$.dueInvoiceCount").value(0))
        .andExpect(jsonPath("$.nextDueOn").value(nullValue()))
        .andExpect(jsonPath("$.billableCount").value(0))
        .andExpect(jsonPath("$.rate").value(6000))
        .andExpect(jsonPath("$.rateSource").value("service"))
        .andExpect(jsonPath("$.recipient.name").value("Sam"))
        .andExpect(jsonPath("$.recipient.addressLines").value(nullValue()));
    // Sans tarif ni prestation : none.
    UUID zoe = patient(bob, "Zoé K.", "Zoé", "Klein");
    patientBilling(bob, zoe)
        .andExpect(jsonPath("$.rate").value(nullValue()))
        .andExpect(jsonPath("$.rateSource").value("none"))
        .andExpect(jsonPath("$.recipient.name").value("Zoé Klein"));
  }

  @Test
  void patientBillingReadsAnArchivedPatientAndHidesAnotherPractitionersOne() throws Exception {
    jdbc.update("update patient set archived_at = now() where id = ?", lea);
    patientBilling(alice, lea)
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.patient.archived").value(true));
    patientBilling(bob, theo)
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("PATIENT_NOT_FOUND"));
    patientBilling(alice, UUID.randomUUID())
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("PATIENT_NOT_FOUND"));
    perform(MockMvcRequestBuilders.get("/api/patients/pas-un-uuid/billing"), alice, null)
        .andExpect(status().isBadRequest());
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
        "insert into billing_settings (practitioner_id, tenant_id, siret, address_lines)"
            + " values (?, ?, '73282932000074', '12 rue des Lilas')",
        owner,
        tenant);
    service(owner, "Séance", 6000, true);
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

  private void row(UUID owner, UUID patient, LocalDate occurredOn, String state) {
    jdbc.update(
        "insert into billable_session (session_entry_id, tenant_id, practitioner_id, patient_id,"
            + " occurred_on, modality, duration_min, state) values (?, ?, ?, ?, ?, 'in_person', 50,"
            + " ?)",
        UUID.randomUUID(),
        tenant,
        owner,
        patient,
        Date.valueOf(occurredOn),
        state);
  }

  /** Facture émise écrite en SQL, avec son échéance. */
  private UUID issuedInSql(
      UUID owner, UUID patient, long totalCents, LocalDate issueDate, LocalDate dueOn) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into invoice (id, tenant_id, practitioner_id, patient_id, kind, status, number,"
            + " recipient_name, issue_date, due_term, due_on, issuer_snapshot, subtotal_cents,"
            + " total_cents, issued_at) values (?, ?, ?, ?, 'invoice', 'issued', ?,"
            + " 'Destinataire', ?, 'date', ?, cast('{\"name\":\"Dr\"}' as jsonb), ?, ?, now())",
        id,
        tenant,
        owner,
        patient,
        "S-2026-" + String.format(Locale.ROOT, "%04d", ++sequence),
        Date.valueOf(issueDate),
        Date.valueOf(dueOn),
        totalCents,
        totalCents);
    return id;
  }

  private UUID creditNoteInSql(UUID owner, UUID patient, UUID cancels, long refundDueCents) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into invoice (id, tenant_id, practitioner_id, patient_id, kind, status, number,"
            + " cancels_invoice_id, recipient_name, issue_date, due_term, issuer_snapshot,"
            + " subtotal_cents, total_cents, refund_due_cents, issued_at) values (?, ?, ?, ?,"
            + " 'credit_note', 'issued', ?, ?, 'Destinataire', ?, 'on_receipt',"
            + " cast('{\"name\":\"Dr\"}' as jsonb), 5000, 5000, ?, now())",
        id,
        tenant,
        owner,
        patient,
        "AV-2026-" + String.format(Locale.ROOT, "%04d", ++sequence),
        cancels,
        Date.valueOf(JUNE_15),
        refundDueCents);
    return id;
  }

  // ---- outils : HTTP

  private ResultActions pay(UUID who, UUID invoice, long amount, String mode, LocalDate on)
      throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/payments"),
        who,
        "{\"amount\":" + amount + ",\"mode\":\"" + mode + "\",\"receivedOn\":\"" + on + "\"}");
  }

  private ResultActions summary(UUID who) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/billing/summary"), who, null);
  }

  private ResultActions patientBilling(UUID who, UUID patient) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/patients/" + patient + "/billing"), who, null);
  }

  private static UUID id(MvcResult result) throws Exception {
    return UUID.fromString(
        JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), "$.id"));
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
