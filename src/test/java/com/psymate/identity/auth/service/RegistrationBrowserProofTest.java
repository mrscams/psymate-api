package com.psymate.identity.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Base64;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseCookie;

/** Audit de novembre 2026, H-1 : preuve « ce navigateur a fait l'inscription ». */
class RegistrationBrowserProofTest {

  private static final String KEY = Base64.getEncoder().encodeToString(new byte[32]);
  private static final String OTHER_KEY =
      Base64.getEncoder().encodeToString("une-autre-cle-de-32-octets-pile!".getBytes());

  private final RegistrationBrowserProof proof = new RegistrationBrowserProof(KEY);

  @Test
  void theValueIssuedForAnAccountMatchesThatAccountOnly() {
    UUID account = UUID.randomUUID();
    String value = proof.issue(account).getValue();

    assertThat(proof.matches(account, value)).isTrue();
    assertThat(proof.matches(UUID.randomUUID(), value)).isFalse();
  }

  @Test
  void absentEmptyOrAlteredValuesNeverMatch() {
    UUID account = UUID.randomUUID();
    String value = proof.issue(account).getValue();

    assertThat(proof.matches(account, null)).isFalse();
    assertThat(proof.matches(account, "")).isFalse();
    assertThat(proof.matches(account, value.substring(1))).isFalse();
    assertThat(proof.matches(account, value + "A")).isFalse();
    assertThat(proof.matches(account, "é".repeat(43))).isFalse();
  }

  @Test
  void aValueSignedUnderAnotherKeyDoesNotMatch() {
    UUID account = UUID.randomUUID();
    String foreign = new RegistrationBrowserProof(OTHER_KEY).issue(account).getValue();

    assertThat(proof.matches(account, foreign)).isFalse();
  }

  @Test
  void theValueIsStableAndSaysNothingOfTheAccount() {
    UUID account = UUID.randomUUID();
    String value = proof.issue(account).getValue();

    // Rien n'est stocké : un renvoi du lien ne change pas la valeur attendue.
    assertThat(proof.issue(account).getValue()).isEqualTo(value);
    // HMAC-SHA-256 en base64url sans remplissage : 43 caractères, sans l'identifiant.
    assertThat(value).hasSize(43).matches("[A-Za-z0-9_-]+").doesNotContain(account.toString());
  }

  @Test
  void theCookieIsHttpOnlySecureLaxAndLimitedToTheAuthRoutes() {
    ResponseCookie cookie = proof.issue(UUID.randomUUID());

    assertThat(cookie.getName()).isEqualTo(RegistrationBrowserProof.COOKIE);
    assertThat(cookie.isHttpOnly()).isTrue();
    assertThat(cookie.isSecure()).isTrue();
    assertThat(cookie.getSameSite()).isEqualTo("Lax");
    assertThat(cookie.getPath()).isEqualTo("/api/auth");
    assertThat(cookie.getMaxAge()).isEqualTo(RegistrationBrowserProof.MAX_AGE);
    assertThat(cookie.getDomain()).isNull();
  }

  @Test
  void theClearingCookieExpiresAtOnceOnTheSamePath() {
    ResponseCookie cleared = proof.clear();

    assertThat(cleared.getName()).isEqualTo(RegistrationBrowserProof.COOKIE);
    assertThat(cleared.getValue()).isEmpty();
    assertThat(cleared.getMaxAge()).isZero();
    assertThat(cleared.getPath()).isEqualTo("/api/auth");
  }

  @Test
  void aKeyThatIsNot32BytesOfBase64IsRefusedAtStartup() {
    assertThatThrownBy(() -> new RegistrationBrowserProof("pas-du-base64-!!"))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(
            () -> new RegistrationBrowserProof(Base64.getEncoder().encodeToString(new byte[16])))
        .isInstanceOf(IllegalStateException.class);
  }
}
