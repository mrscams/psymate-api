package com.psymate.identity.auth.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.psymate.identity.auth.AbstractLoginIT;
import com.psymate.identity.auth.RegistrationFixtures;
import com.psymate.testsupport.MailpitClient;
import com.psymate.testsupport.SharedMailpit;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MvcResult;
import tools.jackson.databind.JsonNode;

/**
 * Audit de novembre 2026, M-3 : les routes de compte ouvertes sans session sont limitées par IP, et
 * les demandes de réinitialisation par adresse e-mail. Le profil test relève ces limites pour les
 * autres tests ; ce contexte remet les valeurs de {@code application.yml}.
 */
@TestPropertySource(
    properties = {
      "app.rate-limits.rules.auth-register.limit=10",
      "app.rate-limits.rules.auth-login.limit=30",
      "app.rate-limits.rules.auth-password-reset-request.limit=10",
      "app.rate-limits.rules.auth-password-reset-confirm.limit=10",
      "app.rate-limits.rules.auth-password-change.limit=10",
      "app.rate-limits.rules.auth-email-change.limit=10",
      "app.rate-limits.rules.auth-email-link.limit=30",
      "app.rate-limits.rules.me-appeal.limit=10",
      "app.rate-limits.rules.me-export.limit=10",
      "app.rate-limits.rules.auth-password-reset-address.limit=3"
    })
class AuthRateLimitIT extends AbstractLoginIT {

  private static final AtomicInteger NEXT_IP = new AtomicInteger();

  private static final String RESET_SUBJECT = "réinitialisation";

  private final MailpitClient mails = new MailpitClient(SharedMailpit.container());

  /** Une adresse IP que rien d'autre n'a utilisée dans ce contexte. */
  private static String freshIp() {
    int n = NEXT_IP.incrementAndGet();
    return "198.51.100." + n;
  }

  private static String unknownEmail() {
    return "inconnu-" + UUID.randomUUID().toString().substring(0, 8) + "@example.org";
  }

  private int register(String ip) throws Exception {
    return post(
            "/api/auth/register",
            RegistrationFixtures.payload(newEmail(), PASSWORD, "psychologist"),
            null,
            ip)
        .getResponse()
        .getStatus();
  }

  private MvcResult requestReset(String email, String ip) throws Exception {
    return post("/api/auth/password-reset/request", Map.of("email", email), null, ip);
  }

  private void awaitResetMails(String email, int expected) throws Exception {
    long deadline = System.nanoTime() + Duration.ofSeconds(90).toNanos();
    while (mails.count(email, RESET_SUBJECT) < expected) {
      assertThat(System.nanoTime()).as("reset e-mail %s received", expected).isLessThan(deadline);
      Thread.sleep(100);
    }
  }

  private int resetTokens(String email) {
    return jdbc.queryForObject(
        "select count(*) from auth_token where kind = 'password_reset' and practitioner_id = ?",
        Integer.class,
        idOf(email));
  }

  private void assertRateLimited(MvcResult r) throws Exception {
    assertThat(r.getResponse().getStatus()).isEqualTo(429);
    assertThat(r.getResponse().getContentType()).startsWith("application/problem+json");
    assertThat(Long.parseLong(r.getResponse().getHeader("Retry-After"))).isPositive();
    JsonNode body = body(r);
    assertThat(body.path("code").asString()).isEqualTo("RATE_LIMITED");
    assertThat(body.path("retryAfterSeconds").asLong()).isPositive();
  }

  @Test
  void theEleventhRegistrationFromOneAddressIsRefused() throws Exception {
    String ip = freshIp();
    for (int i = 0; i < 10; i++) {
      assertThat(register(ip)).isEqualTo(201);
    }

    MvcResult refused =
        post(
            "/api/auth/register",
            RegistrationFixtures.payload(newEmail(), PASSWORD, "psychologist"),
            null,
            ip);

    assertRateLimited(refused);
    // L'alias déprécié partage le même compteur ; une autre adresse n'est pas touchée.
    assertThat(
            post(
                    "/api/auth/signup",
                    RegistrationFixtures.payload(newEmail(), PASSWORD, "psychologist"),
                    null,
                    ip)
                .getResponse()
                .getStatus())
        .isEqualTo(429);
    assertThat(register(freshIp())).isEqualTo(201);
  }

  @Test
  void aRefusedRegistrationCreatesNothing() throws Exception {
    String ip = freshIp();
    for (int i = 0; i < 10; i++) {
      register(ip);
    }
    String email = newEmail();

    MvcResult refused =
        post(
            "/api/auth/register",
            RegistrationFixtures.payload(email, PASSWORD, "psychologist"),
            null,
            ip);

    assertThat(refused.getResponse().getStatus()).isEqualTo(429);
    assertThat(refused.getResponse().getHeaders("Set-Cookie")).isEmpty();
    assertThat(
            jdbc.queryForObject(
                "select count(*) from practitioner where email_normalized = ?",
                Integer.class,
                email))
        .isZero();
  }

  @Test
  void loginAttemptsFromOneAddressAreCappedWhateverTheAccount() throws Exception {
    String ip = freshIp();
    for (int i = 0; i < 30; i++) {
      assertThat(login(unknownEmail(), "Mauvais-Secret-2026", null, ip).getResponse().getStatus())
          .isEqualTo(401);
    }

    assertRateLimited(login(unknownEmail(), "Mauvais-Secret-2026", null, ip));
    // Un compte réel est refusé de la même façon depuis cette adresse, pas depuis une autre.
    String email = account();
    assertThat(login(email, PASSWORD, null, ip).getResponse().getStatus()).isEqualTo(429);
    assertThat(login(email, PASSWORD, null, freshIp()).getResponse().getStatus()).isEqualTo(200);
  }

  @Test
  void theFourthResetRequestForOneAddressIsRefusedAndTheLastLinkStillWorks() throws Exception {
    String email = account();
    for (int i = 1; i <= 3; i++) {
      // Trois adresses IP différentes : c'est bien l'adresse e-mail qui est comptée.
      assertThat(requestReset(email, freshIp()).getResponse().getStatus()).isEqualTo(202);
      // Les e-mails partent en arrière-plan : on attend celui-ci avant la demande suivante, pour
      // que le dernier reçu soit bien celui du lien encore actif.
      awaitResetMails(email, i);
    }
    String text = mails.lastText(email, RESET_SUBJECT);
    assertThat(text).isNotNull();
    Matcher link = Pattern.compile("token=([A-Za-z0-9_-]+)").matcher(text);
    assertThat(link.find()).isTrue();

    MvcResult refused = requestReset(email.toUpperCase(), freshIp());

    assertRateLimited(refused);
    assertThat(resetTokens(email)).isEqualTo(3);
    // La demande refusée n'a pas invalidé le lien déjà reçu.
    assertThat(
            post(
                    "/api/auth/password-reset/confirm",
                    Map.of("token", link.group(1), "password", "Repris-En-Main-2026-xK"),
                    null,
                    freshIp())
                .getResponse()
                .getStatus())
        .isEqualTo(204);
  }

  /**
   * Second plafond, relu en base : trois liens déjà créés dans l'heure pour ce compte, et un
   * compteur en mémoire qui n'en sait rien (redémarrage, autre instance, table saturée). La demande
   * répond 202 comme pour une adresse inconnue, sans rien envoyer ni invalider.
   */
  @Test
  void theResetCapHoldsWhenTheInMemoryCounterKnowsNothing() throws Exception {
    String email = account();
    UUID id = idOf(email);
    for (int i = 0; i < 3; i++) {
      jdbc.update(
          "insert into auth_token (id, practitioner_id, kind, token_hash, expires_at, created_at)"
              + " values (?, ?, 'password_reset', ?, now() + interval '30 minutes', now())",
          UUID.randomUUID(),
          id,
          "hash-" + UUID.randomUUID());
    }

    assertThat(requestReset(email, freshIp()).getResponse().getStatus()).isEqualTo(202);

    assertThat(resetTokens(email)).isEqualTo(3);
    assertThat(
            jdbc.queryForObject(
                "select count(*) from auth_token where practitioner_id = ?"
                    + " and kind = 'password_reset' and consumed_at is null",
                Integer.class,
                id))
        .isEqualTo(3);
  }

  @Test
  void theLinksReceivedByEmailShareOneCapPerAddress() throws Exception {
    String ip = freshIp();
    Map<String, Object> bogus = Map.of("token", "jeton-qui-n-existe-pas");
    for (int i = 0; i < 15; i++) {
      assertThat(post("/api/auth/email/confirm", bogus, null, ip).getResponse().getStatus())
          .isNotEqualTo(429);
      assertThat(
              post("/api/auth/email/resend", Map.of("email", unknownEmail()), null, ip)
                  .getResponse()
                  .getStatus())
          .isNotEqualTo(429);
    }

    assertRateLimited(post("/api/auth/email/confirm", bogus, null, ip));
    assertRateLimited(post("/api/auth/email/resend", Map.of("email", unknownEmail()), null, ip));
  }

  @Test
  void resetRequestsForAnUnknownAddressAreCappedTheSameWay() throws Exception {
    String email = unknownEmail();
    for (int i = 0; i < 3; i++) {
      assertThat(requestReset(email, freshIp()).getResponse().getStatus()).isEqualTo(202);
    }

    assertRateLimited(requestReset(email, freshIp()));
  }

  @Test
  void resetRequestsFromOneAddressAreCappedAcrossAccounts() throws Exception {
    String ip = freshIp();
    for (int i = 0; i < 10; i++) {
      assertThat(requestReset(unknownEmail(), ip).getResponse().getStatus()).isEqualTo(202);
    }

    assertRateLimited(requestReset(unknownEmail(), ip));
  }

  @Test
  void theOtherAccountRoutesAreCappedBeforeAnyCredentialIsRead() throws Exception {
    Map<String, Object> anyBody = Map.of("email", unknownEmail(), "password", "x");
    for (String route :
        new String[] {
          "/api/auth/password/change",
          "/api/auth/email/change",
          "/api/auth/password-reset/confirm",
          "/api/me/appeal",
          "/api/me/export"
        }) {
      String ip = freshIp();
      for (int i = 0; i < 10; i++) {
        assertThat(post(route, anyBody, null, ip).getResponse().getStatus())
            .as(route + " call " + (i + 1))
            .isNotEqualTo(429);
      }
      assertThat(post(route, anyBody, null, ip).getResponse().getStatus())
          .as(route + " eleventh call")
          .isEqualTo(429);
    }
  }
}
