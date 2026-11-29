package com.psymate.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.hasSize;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.testsupport.MailpitClient;
import com.psymate.testsupport.SharedMailpit;
import com.psymate.testsupport.SharedPostgres;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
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
import org.testcontainers.containers.GenericContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Envoi d'une facture ou d'un avoir par e-mail (M15-11, L5.3 {@code send} ; G Q94, Q95), lu dans
 * Mailpit (Testcontainers, {@link SharedMailpit}) : destinataire, expéditeur « {praticien} via
 * PsyMate », Reply-To du praticien, PDF rangé joint, aucun autre contenu que le texte envoyé,
 * variables remplacées ; plafond de 30 envois par heure (le 31e répond 429) ; aucune adresse dans
 * les journaux ; historique {@code sent} ; chaque code ; isolement entre praticiens. Chaque test a
 * ses propres adresses (le Mailpit est partagé par la tranche).
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import({SharedPostgres.class, SharedMailpit.class})
@ExtendWith(OutputCaptureExtension.class)
class InvoiceSendIT {

  private static final ZoneId PARIS = ZoneId.of("Europe/Paris");
  private static final JsonMapper JSON = JsonMapper.builder().build();
  private static final String BODY =
      "Bonjour,\n\nVeuillez trouver ci-joint la facture {numéro}, d’un montant de {montant}."
          + "\nReste dû : {reste dû}. Échéance : {échéance}.\n\nClaire Moreau";

  @Autowired private MockMvc mvc;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private Clock clock;
  private final GenericContainer<?> mailpit = SharedMailpit.container();
  private final HttpClient http = HttpClient.newHttpClient();

  private MailpitClient mails;
  private UUID tenant;
  private UUID alice;
  private UUID bob;
  private UUID theo;
  private String tag;
  private String replyTo;
  private LocalDate today;

  @BeforeEach
  void fixtures() {
    SecurityContextHolder.clearContext();
    mails = new MailpitClient(mailpit);
    tenant = UUID.randomUUID();
    tag = tenant.toString().substring(0, 8);
    jdbc.update("insert into tenant (id, name) values (?, 'Cabinet envois')", tenant);
    alice = practitioner("Claire Moreau");
    bob = practitioner("Marc Petit");
    theo = patient(alice);
    replyTo = "cabinet-" + tag + "@example.test";
    settings(alice, replyTo);
    service(alice);
    today = LocalDate.now(clock.withZone(PARIS));
  }

  @AfterEach
  void clearSecurity() {
    SecurityContextHolder.clearContext();
  }

  // ---- message reçu

  @Test
  void theMessageReceivedHasTheRecipientTheReplyToThePdfAndNothingElse(CapturedOutput output)
      throws Exception {
    UUID invoice = issued(alice, 12_000);
    String to = "patient-" + tag + "@example.test";

    send(alice, invoice, to, "Facture {numéro}", BODY, "invoice").andExpect(status().isAccepted());

    String number = number(1);
    JsonNode message = mails.awaitMessage(to);
    assertThat(message).as("message reçu").isNotNull();
    assertThat(message.path("To")).hasSize(1);
    assertThat(message.path("To").get(0).path("Address").asString()).isEqualTo(to);
    assertThat(message.path("Cc")).isEmpty();
    assertThat(message.path("Bcc")).isEmpty();
    assertThat(message.path("From").path("Address").asString()).isEqualTo("test@gmail.com");
    assertThat(message.path("From").path("Name").asString())
        .isEqualTo("Dr Claire Moreau via PsyMate");
    assertThat(message.path("ReplyTo")).hasSize(1);
    assertThat(message.path("ReplyTo").get(0).path("Address").asString()).isEqualTo(replyTo);
    assertThat(message.path("Subject").asString()).isEqualTo("Facture " + number);
    // Le texte envoyé, variables remplacées, et rien d'autre : ni HTML, ni pièce en ligne.
    String expected =
        "Bonjour,\n\nVeuillez trouver ci-joint la facture "
            + number
            + ", d’un montant de 120,00 €.\nReste dû : 120,00 €. Échéance : "
            + String.format(
                Locale.ROOT,
                "%02d/%02d/%d",
                today.getDayOfMonth(),
                today.getMonthValue(),
                today.getYear())
            + ".\n\nClaire Moreau";
    assertThat(normalized(message.path("Text").asString())).isEqualTo(expected);
    assertThat(message.path("HTML").asString()).isEmpty();
    assertThat(message.path("Inline")).isEmpty();
    // Une seule pièce jointe : le PDF rangé à l'émission, octet pour octet.
    assertThat(message.path("Attachments")).hasSize(1);
    JsonNode attachment = message.path("Attachments").get(0);
    assertThat(attachment.path("FileName").asString()).isEqualTo(number + ".pdf");
    assertThat(attachment.path("ContentType").asString()).isEqualTo("application/pdf");
    byte[] attached = part(message.path("ID").asString(), attachment.path("PartID").asString());
    byte[] stored =
        perform(MockMvcRequestBuilders.get("/api/invoices/" + invoice + "/pdf"), alice, null)
            .andReturn()
            .getResponse()
            .getContentAsByteArray();
    assertThat(attached).isEqualTo(stored);

    // Historique : sent, avec l'adresse et le modèle (G Q94).
    get(alice, invoice)
        .andExpect(jsonPath("$.history[-1].kind").value("sent"))
        .andExpect(jsonPath("$.history[-1].detail.to").value(to))
        .andExpect(jsonPath("$.history[-1].detail.template").value("invoice"));
    // Aucune adresse dans les journaux (G Q95).
    assertThat(output.getAll()).doesNotContain(to).doesNotContain(replyTo);
  }

  @Test
  void aCreditNoteAndAVoidInvoiceCanBeSentWithAReminderTemplate() throws Exception {
    UUID invoice = issued(alice, 6000);
    String expected = creditNumber(1);
    perform(
            MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/credit-notes"),
            alice,
            "{\"scope\":\"full\",\"reasonCode\":\"wrong_amount\",\"expectedNumber\":\""
                + expected
                + "\"}")
        .andExpect(status().isCreated());
    UUID note =
        UUID.fromString(
            JsonPath.read(
                get(alice, invoice)
                    .andReturn()
                    .getResponse()
                    .getContentAsString(StandardCharsets.UTF_8),
                "$.creditNotes[0].id"));

    String to = "avoir-" + tag + "@example.test";
    send(alice, note, to, "Avoir {numéro}", "Montant {montant}, reste {reste dû}.", "invoice")
        .andExpect(status().isAccepted());
    JsonNode message = mails.awaitMessage(to);
    assertThat(message.path("Subject").asString()).isEqualTo("Avoir " + expected);
    assertThat(normalized(message.path("Text").asString()))
        .isEqualTo("Montant -60,00 €, reste 0,00 €.");
    assertThat(message.path("Attachments").get(0).path("FileName").asString())
        .isEqualTo(expected + ".pdf");
    get(alice, note).andExpect(jsonPath("$.history[-1].kind").value("sent"));

    // La facture annulée s'envoie aussi (copie), avec le modèle de relance.
    String other = "annulee-" + tag + "@example.test";
    send(alice, invoice, other, "Rappel", "Texte", "reminder").andExpect(status().isAccepted());
    assertThat(mails.awaitMessage(other)).isNotNull();
    get(alice, invoice)
        .andExpect(jsonPath("$.history[-1].detail.template").value("reminder"))
        .andExpect(jsonPath("$.history[-1].detail.to").value(other));
  }

  // ---- plafond

  @Test
  void theThirtyFirstSendOfTheHourAnswers429() throws Exception {
    UUID invoice = issued(alice, 6000);
    String to = "plafond-" + tag + "@example.test";
    for (int i = 1; i <= 30; i++) {
      send(alice, invoice, to, "Envoi " + i, "Texte " + i, "invoice")
          .andExpect(status().isAccepted());
    }
    MvcResult blocked =
        send(alice, invoice, to, "Envoi 31", "Texte 31", "invoice")
            .andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("TOO_MANY_EMAILS"))
            .andExpect(jsonPath("$.retryAfterSeconds").isNumber())
            .andExpect(header().exists("Retry-After"))
            .andExpect(header().string("Cache-Control", "no-store"))
            .andReturn();
    long retryAfter = Long.parseLong(blocked.getResponse().getHeader("Retry-After"));
    assertThat(retryAfter).isBetween(1L, 3600L);
    assertThat(mails.count(to, "Envoi 31")).isZero();
    assertThat(sentEvents(invoice)).isEqualTo(30);

    // Le plafond est par praticien : un autre praticien envoie encore.
    settings(bob, "bob-" + tag + "@example.test");
    service(bob);
    UUID nora = patient(bob);
    UUID bobs = issuedFor(bob, nora, 5000);
    String bobTo = "bob-patient-" + tag + "@example.test";
    send(bob, bobs, bobTo, "Facture", "Texte", "invoice").andExpect(status().isAccepted());
    assertThat(mails.awaitMessage(bobTo)).isNotNull();
  }

  /**
   * Audit de novembre 2026, M-6 : le plafond se relit dans l'historique des envois. Trente envois
   * inscrits dans l'heure bloquent le suivant même si le compteur en mémoire est vide (API
   * redémarrée, autre instance) ; un envoi sorti de la fenêtre ne compte plus.
   */
  @Test
  void theHourlyCapIsReadFromTheHistoryOfSends() throws Exception {
    UUID invoice = issued(alice, 6000);
    String to = "historique-" + tag + "@example.test";
    OffsetDateTime now = OffsetDateTime.now(clock);
    for (int i = 0; i < 29; i++) {
      sentEvent(invoice, now.minusMinutes(10 + i));
    }
    sentEvent(invoice, now.minusMinutes(61));

    // 29 envois dans l'heure, un 30e plus ancien : il reste une place.
    send(alice, invoice, to, "Envoi 30", "Texte", "invoice").andExpect(status().isAccepted());

    MvcResult blocked =
        send(alice, invoice, to, "Envoi 31", "Texte", "invoice")
            .andExpect(status().isTooManyRequests())
            .andExpect(jsonPath("$.code").value("TOO_MANY_EMAILS"))
            .andReturn();
    // Le plus ancien des trente sort de la fenêtre dans un peu plus de 20 minutes.
    assertThat(Long.parseLong(blocked.getResponse().getHeader("Retry-After")))
        .isBetween(20 * 60L, 23 * 60L);
    assertThat(mails.count(to, "Envoi 31")).isZero();
  }

  // ---- compte non validé

  /**
   * Audit de novembre 2026, M-6 : un compte inscrit mais non validé par l'administration n'envoie
   * rien depuis l'adresse du produit ; il garde ses factures et leurs PDF.
   */
  @Test
  void anAccountThatIsNotApprovedCannotSendAnything() throws Exception {
    UUID invoice = issued(alice, 6000);
    String to = "non-valide-" + tag + "@example.test";
    for (String status :
        List.of("email_pending", "docs_pending", "under_review", "needs_more", "rejected")) {
      verificationStatus(alice, status);

      send(alice, invoice, to, "Facture {numéro}", BODY, "invoice")
          .andExpect(status().isForbidden())
          .andExpect(jsonPath("$.code").value("ACCOUNT_NOT_APPROVED"));
    }

    assertThat(mails.count(to)).isZero();
    assertThat(sentEvents(invoice)).isZero();
    // La facture et son PDF restent accessibles.
    get(alice, invoice).andExpect(status().isOk());

    verificationStatus(alice, "approved");
    send(alice, invoice, to, "Facture {numéro}", BODY, "invoice").andExpect(status().isAccepted());
    assertThat(mails.awaitMessage(to)).isNotNull();
  }

  // ---- codes

  @Test
  void everyCodeOfTheRouteAndNoAddressInTheLogs(CapturedOutput output) throws Exception {
    UUID invoice = issued(alice, 6000);
    String bad = "pas-une-adresse-" + tag;
    String other = "autre-" + tag + "@example.test";
    expectFieldError(send(alice, invoice, bad, "Objet", "Texte", "invoice"), "to", "EMAIL_INVALID");
    expectFieldError(
        send(alice, invoice, other + ", x@example.test", "Objet", "Texte", "invoice"),
        "to",
        "EMAIL_INVALID");
    expectFieldError(
        send(alice, invoice, null, "Objet", "Texte", "invoice"), "to", "EMAIL_INVALID");
    expectFieldError(
        send(alice, invoice, other, "Objet\r\nBcc: " + other, "Texte", "invoice"),
        "subject",
        "INVALID_VALUE");
    expectFieldError(
        send(alice, invoice, other, "x".repeat(201), "Texte", "invoice"),
        "subject",
        "OUT_OF_RANGE");
    expectFieldError(send(alice, invoice, other, " ", "Texte", "invoice"), "subject", "REQUIRED");
    expectFieldError(
        send(alice, invoice, other, "Objet", "x".repeat(5001), "invoice"), "body", "OUT_OF_RANGE");
    expectFieldError(send(alice, invoice, other, "Objet", null, "invoice"), "body", "REQUIRED");
    expectFieldError(
        send(alice, invoice, other, "Objet", "Texte", "relance"), "template", "INVALID_VALUE");
    expectFieldError(send(alice, invoice, other, "Objet", "Texte", null), "template", "REQUIRED");
    expectFieldError(
        perform(
            MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/send"),
            alice,
            "{\"to\":\""
                + other
                + "\",\"subject\":\"Objet\",\"body\":\"Texte\",\"template\":\"invoice\","
                + "\"cc\":\"x@example.test\"}"),
        "cc",
        "UNKNOWN_FIELD");
    // Une adresse qui n'est pas un texte : message propre à l'envoi, pas celui de to du journal.
    perform(
            MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/send"),
            alice,
            "{\"to\":12,\"subject\":\"Objet\",\"body\":\"Texte\",\"template\":\"invoice\"}")
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
        .andExpect(jsonPath("$.errors[0].field").value("to"))
        .andExpect(jsonPath("$.errors[0].code").value("INVALID_FORMAT"))
        .andExpect(
            jsonPath("$.errors[0].message")
                .value("L'adresse du destinataire s'écrit comme un texte : une adresse e-mail."));
    // Le journal garde son message de date.
    perform(MockMvcRequestBuilders.get("/api/payments?to=demain"), alice, null)
        .andExpect(status().isUnprocessableContent())
        .andExpect(jsonPath("$.errors[0].field").value("to"))
        .andExpect(jsonPath("$.errors[0].message").value("La date s'écrit AAAA-MM-JJ."));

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
    send(alice, draft, other, "Objet", "Texte", "invoice")
        .andExpect(status().isConflict())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_ISSUED"));
    send(alice, UUID.randomUUID(), other, "Objet", "Texte", "invoice")
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_FOUND"));
    perform(
            MockMvcRequestBuilders.post("/api/invoices/pas-un-uuid/send"),
            alice,
            sendBody(other, "Objet", "Texte", "invoice"))
        .andExpect(status().isBadRequest())
        .andExpect(jsonPath("$.code").value("MALFORMED_REQUEST"));
    // Un autre praticien ne voit pas la facture.
    send(bob, invoice, other, "Objet", "Texte", "invoice")
        .andExpect(status().isNotFound())
        .andExpect(jsonPath("$.code").value("INVOICE_NOT_FOUND"));

    assertThat(mails.count(other)).isZero();
    assertThat(sentEvents(invoice)).isZero();
    assertThat(output.getAll()).doesNotContain(other).doesNotContain(bad);
  }

  // ---- outils : base

  private UUID practitioner(String name) {
    UUID id = UUID.randomUUID();
    String email = id + "@example.test";
    jdbc.update(
        "insert into practitioner (id, tenant_id, email, email_normalized, password_hash,"
            + " first_name, last_name, display_name, profession, verification_status)"
            + " values (?, ?, ?, ?, 'x', 'Test', 'Facturation', ?, 'psychologist', 'approved')",
        id,
        tenant,
        email,
        email,
        "Dr " + name);
    return id;
  }

  private void verificationStatus(UUID practitioner, String status) {
    jdbc.update(
        "update practitioner set verification_status = ? where id = ?", status, practitioner);
  }

  private UUID patient(UUID owner) {
    UUID id = UUID.randomUUID();
    jdbc.update(
        "insert into patient (id, tenant_id, owner_id, display_name, first_name, last_name)"
            + " values (?, ?, ?, 'Théo B.', 'Théo', 'Bernard')",
        id,
        tenant,
        owner);
    return id;
  }

  private void settings(UUID owner, String displayEmail) {
    jdbc.update(
        "insert into billing_settings (practitioner_id, tenant_id, siret, address_lines,"
            + " display_email) values (?, ?, '73282932000074', '12 rue des Lilas', ?)",
        owner,
        tenant,
        displayEmail);
  }

  private void service(UUID owner) {
    jdbc.update(
        "insert into billing_service (id, tenant_id, practitioner_id, label, price_cents,"
            + " is_default) values (?, ?, ?, 'Séance', 6000, true)",
        UUID.randomUUID(),
        tenant,
        owner);
  }

  /** Un envoi déjà inscrit dans l'historique, à l'instant donné. */
  private void sentEvent(UUID invoice, OffsetDateTime at) {
    jdbc.update(
        "insert into invoice_event (id, invoice_id, kind, at, detail)"
            + " values (?, ?, 'sent', ?, '{}'::jsonb)",
        UUID.randomUUID(),
        invoice,
        at);
  }

  private int sentEvents(UUID invoice) {
    return jdbc.queryForObject(
        "select count(*) from invoice_event where invoice_id = ? and kind = 'sent'",
        Integer.class,
        invoice);
  }

  private String number(int n) {
    return String.format(Locale.ROOT, "F-%d-%04d", today.getYear(), n);
  }

  private String creditNumber(int n) {
    return String.format(Locale.ROOT, "AV-%d-%04d", today.getYear(), n);
  }

  /** Fins de ligne ramenées à {@code \n}, blancs de fin retirés (transport SMTP). */
  private static String normalized(String text) {
    return text.replace("\r\n", "\n").stripTrailing();
  }

  /** Pièce d'un message, lue dans l'API HTTP de Mailpit. */
  private byte[] part(String messageId, String partId) throws Exception {
    URI uri =
        URI.create(
            "http://"
                + mailpit.getHost()
                + ":"
                + mailpit.getMappedPort(8025)
                + "/api/v1/message/"
                + messageId
                + "/part/"
                + partId);
    return http.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofByteArray())
        .body();
  }

  // ---- outils : HTTP

  private UUID issued(UUID who, int cents) throws Exception {
    return issuedFor(who, theo, cents);
  }

  private UUID issuedFor(UUID who, UUID patient, int cents) throws Exception {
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

  private static String sendBody(String to, String subject, String body, String template)
      throws Exception {
    java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
    m.put("to", to);
    m.put("subject", subject);
    m.put("body", body);
    m.put("template", template);
    return JSON.writeValueAsString(m);
  }

  private ResultActions send(
      UUID who, UUID invoice, String to, String subject, String body, String template)
      throws Exception {
    return perform(
        MockMvcRequestBuilders.post("/api/invoices/" + invoice + "/send"),
        who,
        sendBody(to, subject, body, template));
  }

  private ResultActions get(UUID who, UUID invoice) throws Exception {
    return perform(MockMvcRequestBuilders.get("/api/invoices/" + invoice), who, null);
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
        .andExpect(jsonPath("$.errors", hasSize(1)))
        .andExpect(jsonPath("$.errors[0].field").value(field))
        .andExpect(jsonPath("$.errors[0].code").value(code))
        .andExpect(jsonPath("$.errors[0].message").isNotEmpty());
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
