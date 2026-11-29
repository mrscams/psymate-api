package com.psymate.identity.auth.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;

/**
 * Preuve « ce navigateur a fait l'inscription » (audit de novembre 2026, H-1). L'inscription pose
 * un cookie dont la valeur est un HMAC-SHA-256 de l'identifiant du compte créé, sous une clé
 * dérivée de {@code app.crypto.key}. Le lien de confirmation n'ouvre une session que si la requête
 * porte ce cookie pour ce compte : celui qui inscrit l'adresse d'un tiers ne reçoit pas le lien, et
 * le tiers qui suit le lien n'a pas le cookie, donc n'est jamais connecté à un compte dont un autre
 * a choisi le mot de passe.
 *
 * <p>Rien n'est stocké : la valeur se recalcule à la confirmation, et un renvoi du lien ne
 * l'invalide pas. Une inscription qui ne crée aucun compte (adresse déjà connue) reçoit un cookie
 * de même forme, calculé sur un identifiant aléatoire, pour que la réponse reste identique.
 *
 * <p>Le cookie garde les valeurs des inscriptions précédentes du même navigateur ({@link
 * #MAX_VALUES} au plus, séparées par un point, la plus récente en tête) : soumettre deux fois le
 * formulaire ne remplace pas la valeur du compte créé par une valeur leurre. Les valeurs reprises
 * sont filtrées sur leur forme exacte, dans les deux cas de la même façon.
 */
@Component
public class RegistrationBrowserProof {

  /** Nom du cookie, limité à {@code /api/auth}. */
  public static final String COOKIE = "PSYMATE_REGISTRATION";

  /** Durée du cookie : au-delà, le praticien se connecte lui-même après avoir confirmé. */
  static final Duration MAX_AGE = Duration.ofDays(7);

  /** Nombre de valeurs gardées dans le cookie : la nouvelle et les deux précédentes. */
  static final int MAX_VALUES = 3;

  private static final String PATH = "/api/auth";
  private static final String KEY_LABEL = "psymate-registration-browser";
  private static final String PREFIX = "registration-browser|";
  private static final char SEPARATOR = '.';

  /** HMAC-SHA-256 en base64url sans remplissage : 43 caractères. */
  private static final int VALUE_LENGTH = 43;

  private static final Pattern VALUE = Pattern.compile("[A-Za-z0-9_-]{" + VALUE_LENGTH + "}");
  private static final int MAX_LENGTH = MAX_VALUES * (VALUE_LENGTH + 1) - 1;

  private final SecretKeySpec macKey;

  RegistrationBrowserProof(@Value("${app.crypto.key}") String base64Key) {
    byte[] raw;
    try {
      raw = Base64.getDecoder().decode(base64Key.trim());
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("app.crypto.key doit être une clé de 32 octets en base64", e);
    }
    if (raw.length != 32) {
      throw new IllegalStateException("app.crypto.key doit faire 32 octets (AES-256)");
    }
    // Clé propre à cet usage : jamais la clé de chiffrement elle-même.
    this.macKey =
        new SecretKeySpec(hmac(new SecretKeySpec(raw, "HmacSHA256"), KEY_LABEL), "HmacSHA256");
  }

  /**
   * Cookie à poser dans la réponse de l'inscription pour ce compte (ou cet identifiant leurre).
   *
   * @param presented valeur du cookie déjà porté par la requête, ou {@code null} ; ses valeurs bien
   *     formées sont gardées derrière la nouvelle
   */
  public ResponseCookie issue(UUID practitionerId, String presented) {
    StringBuilder value = new StringBuilder(valueFor(practitionerId));
    int kept = 1;
    for (String earlier : values(presented)) {
      if (kept == MAX_VALUES) {
        break;
      }
      value.append(SEPARATOR).append(earlier);
      kept++;
    }
    return cookie(value.toString(), MAX_AGE);
  }

  /** Cookie d'effacement, posé une fois le lien de confirmation suivi. */
  public ResponseCookie clear() {
    return cookie("", Duration.ZERO);
  }

  /**
   * Vrai si l'une des valeurs présentées est celle émise pour ce compte ; chaque comparaison est en
   * temps constant.
   */
  public boolean matches(UUID practitionerId, String presented) {
    byte[] expected = valueFor(practitionerId).getBytes(StandardCharsets.US_ASCII);
    boolean found = false;
    for (String candidate : values(presented)) {
      found |= MessageDigest.isEqual(expected, candidate.getBytes(StandardCharsets.US_ASCII));
    }
    return found;
  }

  String valueFor(UUID practitionerId) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(hmac(macKey, PREFIX + practitionerId));
  }

  /** Valeurs bien formées d'un cookie présenté ; rien si le cookie est absent ou trop long. */
  private static List<String> values(String presented) {
    if (presented == null || presented.length() > MAX_LENGTH) {
      return List.of();
    }
    List<String> values = new ArrayList<>(MAX_VALUES);
    int start = 0;
    while (start <= presented.length()) {
      int end = presented.indexOf(SEPARATOR, start);
      if (end < 0) {
        end = presented.length();
      }
      String part = presented.substring(start, end);
      if (VALUE.matcher(part).matches()) {
        values.add(part);
      }
      start = end + 1;
    }
    return values;
  }

  private static ResponseCookie cookie(String value, Duration maxAge) {
    return ResponseCookie.from(COOKIE, value)
        .httpOnly(true)
        .secure(true)
        .sameSite("Lax")
        .path(PATH)
        .maxAge(maxAge)
        .build();
  }

  private static byte[] hmac(SecretKeySpec key, String data) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(key);
      return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }
}
