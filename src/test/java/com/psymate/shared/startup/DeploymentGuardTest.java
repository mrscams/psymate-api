package com.psymate.shared.startup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.env.MockEnvironment;

/**
 * Audit de novembre 2026, M-8 : hors des profils local et test, l'API ne démarre pas avec une
 * valeur d'exemple de application.yml ; sans profil, elle n'en reçoit aucune.
 */
class DeploymentGuardTest {

  private static final String LOCAL_KEY = "ZGV2LW9ubHkta2V5LW5vdC1hLXNlY3JldC0wMDAwMDA=";
  private static final String TEST_KEY = "dGVzdC1vbmx5LWtleS0zMi1ieXRlcy0wMTIzNDU2Nzg=";
  private static final String OWN_KEY = Base64.getEncoder().encodeToString(new byte[32]);
  private static final String EXAMPLE_SECRET = "exemple-non-secret-booking-hash-dev-et-tests";

  private static MockEnvironment profile(String... profiles) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(profiles);
    return environment;
  }

  @Test
  void aPublishedCryptoKeyStopsTheStartupOutsideLocalAndTest() {
    for (String key : new String[] {LOCAL_KEY, TEST_KEY, "  " + LOCAL_KEY + " "}) {
      assertThatThrownBy(
              () -> new DeploymentGuard(profile("prod"), key, "un-secret-propre", "framework"))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("app.crypto.key")
          // Le message nomme la propriété, jamais la valeur.
          .hasMessageNotContaining(key.trim());
    }
  }

  @Test
  void thePublishedBookingSecretStopsTheStartupOutsideLocalAndTest() {
    assertThatThrownBy(
            () -> new DeploymentGuard(profile("prod"), OWN_KEY, EXAMPLE_SECRET, "framework"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("app.booking.hash-secret")
        .hasMessageNotContaining(EXAMPLE_SECRET);
    // Aucun profil du tout, ou le profil cli seul : même refus.
    assertThatThrownBy(() -> new DeploymentGuard(profile(), LOCAL_KEY, EXAMPLE_SECRET, "framework"))
        .hasMessageContaining("app.crypto.key")
        .hasMessageContaining("app.booking.hash-secret");
    assertThatThrownBy(
            () -> new DeploymentGuard(profile("cli"), LOCAL_KEY, "un-secret-propre", "framework"))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  void developmentValuesAreAcceptedInLocalAndTestOnly() {
    assertThatCode(
            () -> new DeploymentGuard(profile("local"), LOCAL_KEY, EXAMPLE_SECRET, "framework"))
        .doesNotThrowAnyException();
    assertThatCode(
            () -> new DeploymentGuard(profile("test"), TEST_KEY, EXAMPLE_SECRET, "framework"))
        .doesNotThrowAnyException();
    assertThatCode(
            () ->
                new DeploymentGuard(
                    profile("local", "cli"), LOCAL_KEY, EXAMPLE_SECRET, "framework"))
        .doesNotThrowAnyException();
  }

  @Test
  void valuesOfTheEnvironmentItselfAreAccepted() {
    assertThatCode(
            () -> new DeploymentGuard(profile("prod"), OWN_KEY, "un-secret-propre", "framework"))
        .doesNotThrowAnyException();
    assertThat(DeploymentGuard.publishedSecrets(OWN_KEY, "un-secret-propre")).isEmpty();
    assertThat(DeploymentGuard.publishedSecrets(null, null)).isEmpty();
  }

  @Test
  void aDevelopmentProfileMixedWithAnotherDoesNotLiftTheGuard() {
    assertThatThrownBy(
            () -> new DeploymentGuard(profile("prod", "local"), LOCAL_KEY, EXAMPLE_SECRET, "none"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("app.crypto.key");
    assertThatThrownBy(
            () ->
                new DeploymentGuard(profile("test", "prod"), TEST_KEY, "un-secret-propre", "none"))
        .isInstanceOf(IllegalStateException.class);
    assertThat(DeploymentGuard.isDevelopment(profile("local"))).isTrue();
    assertThat(DeploymentGuard.isDevelopment(profile("local", "cli"))).isTrue();
    assertThat(DeploymentGuard.isDevelopment(profile("test"))).isTrue();
    assertThat(DeploymentGuard.isDevelopment(profile("cli"))).isFalse();
    assertThat(DeploymentGuard.isDevelopment(profile())).isFalse();
    assertThat(DeploymentGuard.isDevelopment(profile("prod", "local"))).isFalse();
  }

  @Test
  void theForwardedHeadersStrategyMustBeChosenOutsideDevelopment() {
    for (String unset : new String[] {null, "", "  "}) {
      assertThatThrownBy(
              () -> new DeploymentGuard(profile("prod"), OWN_KEY, "un-secret-propre", unset))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("server.forward-headers-strategy");
    }
    for (String chosen : new String[] {"framework", "native", "none"}) {
      assertThatCode(
              () -> new DeploymentGuard(profile("prod"), OWN_KEY, "un-secret-propre", chosen))
          .doesNotThrowAnyException();
    }
    // En développement, rien n'est exigé.
    assertThatCode(() -> new DeploymentGuard(profile("local"), LOCAL_KEY, EXAMPLE_SECRET, null))
        .doesNotThrowAnyException();
  }

  /** application.yml lui-même : sans profil, aucun secret de développement n'est fourni. */
  @Test
  void withoutAProfileTheConfigurationCarriesNoDevelopmentSecret() {
    new ApplicationContextRunner()
        .withInitializer(new ConfigDataApplicationContextInitializer())
        .run(
            ctx -> {
              assertThat(ctx.getEnvironment().getActiveProfiles()).isEmpty();
              assertThat(ctx.getEnvironment().getDefaultProfiles()).containsExactly("default");
              assertThat(ctx.getEnvironment().getProperty("spring.profiles.default")).isNull();
              // Une variable d'environnement du poste fournirait la valeur : on ne lit que le yml.
              if (System.getenv("APP_CRYPTO_KEY") == null) {
                assertThat(ctx.getEnvironment().getProperty("app.crypto.key")).isNull();
              }
              if (System.getenv("APP_BOOKING_HASH_SECRET") == null) {
                assertThat(ctx.getEnvironment().getProperty("app.booking.hash-secret")).isEmpty();
              }
              if (System.getenv("SPRING_DATASOURCE_URL") == null) {
                assertThat(ctx.getEnvironment().getProperty("spring.datasource.url")).isNull();
              }
            });
  }

  /** Les valeurs que le garde refuse sont bien celles des profils local et test. */
  @Test
  void theGuardKnowsTheValuesOfTheLocalAndTestProfiles() {
    for (String profile : new String[] {"local", "test"}) {
      new ApplicationContextRunner()
          .withInitializer(new ConfigDataApplicationContextInitializer())
          .withSystemProperties("spring.profiles.active=" + profile)
          .run(
              ctx -> {
                if (System.getenv("APP_CRYPTO_KEY") != null
                    || System.getenv("APP_BOOKING_HASH_SECRET") != null) {
                  return;
                }
                assertThat(
                        DeploymentGuard.publishedSecrets(
                            ctx.getEnvironment().getProperty("app.crypto.key"),
                            ctx.getEnvironment().getProperty("app.booking.hash-secret")))
                    .as(profile)
                    .containsExactly("app.crypto.key", "app.booking.hash-secret");
              });
    }
  }
}
