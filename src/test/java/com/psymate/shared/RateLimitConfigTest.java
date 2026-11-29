package com.psymate.shared;

import static org.assertj.core.api.Assertions.assertThat;

import com.psymate.shared.ratelimit.RateLimitProperties;
import com.psymate.shared.ratelimit.RateLimitProperties.Key;
import com.psymate.shared.ratelimit.RateLimitProperties.Overflow;
import com.psymate.shared.ratelimit.RateLimitProperties.Rule;
import com.psymate.shared.ratelimit.RateLimiter;
import com.psymate.shared.web.IpAddresses;
import io.github.bucket4j.ConsumptionProbe;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;

/**
 * Garde « aucune valeur de limite n'a changé » (G Q24) : lit le vrai application.yml et vérifie les
 * quatre règles, puis que le limiteur les applique bien.
 */
class RateLimitConfigTest {

  @Configuration(proxyBeanMethods = false)
  @EnableConfigurationProperties(RateLimitProperties.class)
  static class Config {}

  private final ApplicationContextRunner runner =
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withUserConfiguration(Config.class);

  @Test
  void applicationYmlKeepsTheDecidedLimits() {
    runner.run(
        ctx -> {
          RateLimitProperties props = ctx.getBean(RateLimitProperties.class);
          assertThat(props.rules())
              .containsOnlyKeys(
                  "public-directory",
                  "public-contact",
                  "public-booking",
                  "session",
                  "auth-register",
                  "auth-login",
                  "auth-password-reset-request",
                  "auth-password-reset-confirm",
                  "auth-password-change",
                  "auth-email-change",
                  "auth-email-link",
                  "me-appeal",
                  "me-export",
                  "auth-password-reset-address");

          Rule directory = props.rules().get("public-directory");
          assertThat(directory.pattern()).isEqualTo("/api/public/**");
          assertThat(directory.methods()).isEmpty();
          assertThat(directory.key()).isEqualTo(Key.IP);
          assertThat(directory.limit()).isEqualTo(60);
          assertThat(directory.period()).isEqualTo(Duration.ofMinutes(1));

          Rule contact = props.rules().get("public-contact");
          assertThat(contact.pattern()).isEqualTo("/api/public/directory/practitioners/*/contact");
          assertThat(contact.methods()).isEqualTo(Set.of("POST"));
          assertThat(contact.key()).isEqualTo(Key.IP);
          assertThat(contact.limit()).isEqualTo(5);
          assertThat(contact.period()).isEqualTo(Duration.ofHours(1));

          // Prise de rendez-vous en ligne (G Q79, M14-05) : création d'une demande.
          Rule booking = props.rules().get("public-booking");
          assertThat(booking.pattern()).isEqualTo("/api/public/booking/practitioners/*/requests");
          assertThat(booking.methods()).isEqualTo(Set.of("POST"));
          assertThat(booking.key()).isEqualTo(Key.IP);
          assertThat(booking.limit()).isEqualTo(5);
          assertThat(booking.period()).isEqualTo(Duration.ofHours(1));

          Rule session = props.rules().get("session");
          assertThat(session.pattern()).isEqualTo("/api/**");
          assertThat(session.key()).isEqualTo(Key.SESSION);
          assertThat(session.limit()).isEqualTo(600);
          assertThat(session.period()).isEqualTo(Duration.ofMinutes(1));
        });
  }

  /**
   * Routes de compte (audit de novembre 2026, M-3, G Q105). Lu hors des profils local et test, qui
   * relèvent ces limites pour le seed, les e2e et les tests.
   */
  @Test
  void accountRouteRulesKeepTheirLimitsOutsideLocalAndTest() {
    runner
        .withSystemProperties("spring.profiles.active=limites-reelles")
        .run(
            ctx -> {
              Map<String, Rule> rules = ctx.getBean(RateLimitProperties.class).rules();
              for (String hourly :
                  List.of(
                      "auth-register",
                      "auth-password-reset-request",
                      "auth-password-reset-confirm",
                      "auth-password-change",
                      "auth-email-change",
                      "me-appeal",
                      "me-export")) {
                Rule rule = rules.get(hourly);
                assertThat(rule.key()).as(hourly).isEqualTo(Key.IP);
                assertThat(rule.methods()).as(hourly).isEqualTo(Set.of("POST"));
                assertThat(rule.limit()).as(hourly).isEqualTo(10);
                assertThat(rule.period()).as(hourly).isEqualTo(Duration.ofHours(1));
              }
              assertThat(rules.get("auth-register").pattern())
                  .isEqualTo("/api/auth/{route:register|signup}");
              assertThat(rules.get("auth-login").pattern()).isEqualTo("/api/auth/login");
              assertThat(rules.get("auth-login").limit()).isEqualTo(30);
              assertThat(rules.get("auth-login").period()).isEqualTo(Duration.ofMinutes(5));
              assertThat(rules.get("auth-email-link").pattern())
                  .isEqualTo("/api/auth/email/{step:confirm|resend}");
              assertThat(rules.get("auth-email-link").limit()).isEqualTo(30);
              assertThat(rules.get("auth-email-link").period()).isEqualTo(Duration.ofHours(1));

              // Table pleine : les routes de compte laissent passer, les autres partagent un seau.
              rules.forEach(
                  (name, rule) ->
                      assertThat(rule.overflow())
                          .as(name)
                          .isEqualTo(
                              name.startsWith("auth-") || name.startsWith("me-")
                                  ? Overflow.ALLOW
                                  : Overflow.SHARE));

              // Par adresse e-mail (fiche 26) : clé fournie par le service, sans motif ni filtre.
              Rule address = rules.get("auth-password-reset-address");
              assertThat(address.key()).isEqualTo(Key.VALUE);
              assertThat(address.pattern()).isNull();
              assertThat(address.limit()).isEqualTo(3);
              assertThat(address.period()).isEqualTo(Duration.ofHours(1));
            });
  }

  /**
   * Une règle de compte dont la table est pleine laisse passer les nouveaux demandeurs au lieu de
   * les mettre dans un seau commun : assez d'adresses différentes ne ferment pas la connexion à
   * tout le monde. Un demandeur déjà suivi reste limité.
   */
  @Test
  void anAccountRuleLetsNewRequestersThroughWhenItsTableIsFull() {
    Rule rule =
        new Rule("/api/auth/login", Set.of("POST"), Key.IP, 2, Duration.ofHours(1), Overflow.ALLOW);
    RateLimiter limiter = new RateLimiter(new RateLimitProperties(Map.of("login", rule)));
    assertThat(consumed(limiter, "login", "203.0.113.9", 5)).isEqualTo(2);

    for (int i = 0; i < RateLimiter.MAX_TRACKED; i++) {
      limiter.tryConsume("login", "10." + (i >> 16) + "." + ((i >> 8) & 255) + "." + (i & 255));
    }

    assertThat(limiter.tracked("login")).isLessThanOrEqualTo(RateLimiter.MAX_TRACKED);
    assertThat(consumed(limiter, "login", "198.51.100.200", 10)).isEqualTo(10);
    // Déjà suivi avant la saturation : toujours limité.
    assertThat(limiter.tryConsume("login", "203.0.113.9").isConsumed()).isFalse();
  }

  @Test
  void limiterEnforcesTheConfiguredLimits() {
    runner.run(
        ctx -> {
          RateLimiter limiter = new RateLimiter(ctx.getBean(RateLimitProperties.class));
          assertThat(consumed(limiter, "public-directory", "198.51.100.1", 70)).isEqualTo(60);
          assertThat(consumed(limiter, "public-contact", "198.51.100.1", 10)).isEqualTo(5);
          assertThat(consumed(limiter, "session", "session-a", 700)).isEqualTo(600);
          // Un autre demandeur a son propre seau.
          assertThat(consumed(limiter, "public-contact", "198.51.100.2", 10)).isEqualTo(5);
        });
  }

  @Test
  void ipv6IsGroupedBySlash64AndTablesAreBounded() {
    runner.run(
        ctx -> {
          RateLimiter limiter = new RateLimiter(ctx.getBean(RateLimitProperties.class));
          assertThat(IpAddresses.subnetKey("2001:db8:1:2:0:0:0:1"))
              .isEqualTo(IpAddresses.subnetKey("2001:db8:1:2:ffff:0:0:9"));
          assertThat(IpAddresses.subnetKey("2001:db8:1:3::1"))
              .isNotEqualTo(IpAddresses.subnetKey("2001:db8:1:2::1"));
          assertThat(IpAddresses.subnetKey("10.0.0.1")).isEqualTo("10.0.0.1");

          // Deux adresses du même /64 partagent le seau de la règle « ip ».
          for (int i = 0; i < 3; i++) {
            limiter.tryConsume("public-contact", "2001:db8:1:2:0:0:0:" + (i + 1));
          }
          assertThat(limiter.tracked("public-contact")).isEqualTo(1);

          // Au-delà de la borne, les nouveaux demandeurs partagent un seau commun.
          for (int i = 0; i < RateLimiter.MAX_TRACKED + 100; i++) {
            limiter.tryConsume("session", "s" + i);
          }
          assertThat(limiter.tracked("session")).isLessThanOrEqualTo(RateLimiter.MAX_TRACKED + 1);
        });
  }

  private static int consumed(RateLimiter limiter, String rule, String key, int attempts) {
    int ok = 0;
    for (int i = 0; i < attempts; i++) {
      ConsumptionProbe probe = limiter.tryConsume(rule, key);
      if (probe.isConsumed()) {
        ok++;
      }
    }
    return ok;
  }
}
