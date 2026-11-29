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
    String value = proof.issue(account, null).getValue();

    assertThat(proof.matches(account, value)).isTrue();
    assertThat(proof.matches(UUID.randomUUID(), value)).isFalse();
  }

  @Test
  void absentEmptyOrAlteredValuesNeverMatch() {
    UUID account = UUID.randomUUID();
    String value = proof.issue(account, null).getValue();

    assertThat(proof.matches(account, null)).isFalse();
    assertThat(proof.matches(account, "")).isFalse();
    assertThat(proof.matches(account, value.substring(1))).isFalse();
    assertThat(proof.matches(account, value + "A")).isFalse();
    assertThat(proof.matches(account, "é".repeat(43))).isFalse();
  }

  @Test
  void aValueSignedUnderAnotherKeyDoesNotMatch() {
    UUID account = UUID.randomUUID();
    String foreign = new RegistrationBrowserProof(OTHER_KEY).issue(account, null).getValue();

    assertThat(proof.matches(account, foreign)).isFalse();
  }

  @Test
  void theValueIsStableAndSaysNothingOfTheAccount() {
    UUID account = UUID.randomUUID();
    String value = proof.issue(account, null).getValue();

    // Rien n'est stocké : un renvoi du lien ne change pas la valeur attendue.
    assertThat(proof.issue(account, null).getValue()).isEqualTo(value);
    // HMAC-SHA-256 en base64url sans remplissage : 43 caractères, sans l'identifiant.
    assertThat(value).hasSize(43).matches("[A-Za-z0-9_-]+").doesNotContain(account.toString());
  }

  @Test
  void aSecondRegistrationKeepsTheEarlierValueBehindTheNewOne() {
    UUID created = UUID.randomUUID();
    UUID decoy = UUID.randomUUID();
    String first = proof.issue(created, null).getValue();

    // Le formulaire soumis une seconde fois : la valeur leurre ne remplace pas la première.
    String second = proof.issue(decoy, first).getValue();

    assertThat(second).isEqualTo(proof.valueFor(decoy) + "." + first);
    assertThat(proof.matches(created, second)).isTrue();
    assertThat(proof.matches(decoy, second)).isTrue();
    assertThat(proof.matches(UUID.randomUUID(), second)).isFalse();
  }

  @Test
  void theCookieNeverHoldsMoreThanThreeValues() {
    UUID oldest = UUID.randomUUID();
    String value = proof.issue(oldest, null).getValue();
    for (int i = 0; i < RegistrationBrowserProof.MAX_VALUES; i++) {
      value = proof.issue(UUID.randomUUID(), value).getValue();
    }

    assertThat(value.split("\\.")).hasSize(RegistrationBrowserProof.MAX_VALUES);
    assertThat(value).hasSize(3 * 43 + 2);
    // La plus ancienne est sortie : ce compte se connecte lui-même après avoir confirmé.
    assertThat(proof.matches(oldest, value)).isFalse();
  }

  @Test
  void onlyWellFormedEarlierValuesAreCarriedOver() {
    UUID account = UUID.randomUUID();
    String fresh = proof.valueFor(account);
    String wellFormed = proof.valueFor(UUID.randomUUID());

    assertThat(proof.issue(account, "n'importe quoi; Path=/").getValue()).isEqualTo(fresh);
    assertThat(proof.issue(account, "..").getValue()).isEqualTo(fresh);
    assertThat(proof.issue(account, "court." + wellFormed + ".é").getValue())
        .isEqualTo(fresh + "." + wellFormed);
    // Un cookie plus long que trois valeurs est ignoré en entier, à l'émission comme à la lecture.
    String tooLong = String.join(".", wellFormed, wellFormed, wellFormed, fresh);
    assertThat(proof.issue(account, tooLong).getValue()).isEqualTo(fresh);
    assertThat(proof.matches(account, tooLong)).isFalse();
  }

  @Test
  void theCookieIsHttpOnlySecureLaxAndLimitedToTheAuthRoutes() {
    ResponseCookie cookie = proof.issue(UUID.randomUUID(), null);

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
