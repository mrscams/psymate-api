package com.psymate.billing.model;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.Base64;
import java.util.UUID;

/**
 * Curseur opaque du journal des paiements (GET /api/payments, M15-10) : position du dernier élément
 * d'une page dans l'ordre du journal (date de réception décroissante, puis identifiant
 * décroissant), encodée en base64url de {@code AAAA-MM-JJ|uuid}. Un curseur illisible est refusé
 * par l'appelant (422 cursor INVALID_FORMAT).
 *
 * @param receivedOn date de réception du dernier élément
 * @param id identifiant du dernier élément
 */
public record PaymentCursor(LocalDate receivedOn, UUID id) {

  /** Texte opaque du curseur. */
  public String encode() {
    String raw = receivedOn + "|" + id;
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(raw.getBytes(StandardCharsets.UTF_8));
  }

  /** Curseur décodé ; {@link IllegalArgumentException} s'il est illisible. */
  public static PaymentCursor decode(String cursor) {
    try {
      String raw = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
      String[] parts = raw.split("\\|", -1);
      if (parts.length != 2) {
        throw new IllegalArgumentException("cursor");
      }
      return new PaymentCursor(LocalDate.parse(parts[0]), UUID.fromString(parts[1]));
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("cursor", e);
    }
  }
}
