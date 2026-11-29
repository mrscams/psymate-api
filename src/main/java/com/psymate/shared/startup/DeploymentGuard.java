package com.psymate.shared.startup;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Refuse de démarrer hors des profils {@code local} et {@code test} avec un secret de développement
 * (audit de novembre 2026, M-8). Les valeurs d'exemple de {@code application.yml} sont publiques :
 * elles sont dans le dépôt et son historique. Avec elles, la clé {@code app.crypto.key} ne protège
 * plus les secrets TOTP, les justificatifs, les exports, les IBAN ni les URL signées, et {@code
 * app.booking.hash-secret} ne protège plus l'empreinte des adresses des demandeurs.
 *
 * <p>Le contrôle se fait à la construction du bean, donc pendant le démarrage du contexte : aucun
 * port n'est encore ouvert. Le message nomme la propriété, jamais sa valeur.
 */
@Component
public class DeploymentGuard {

  /** Clés {@code app.crypto.key} des profils local et test de {@code application.yml}. */
  static final Set<String> PUBLISHED_CRYPTO_KEYS =
      Set.of(
          "ZGV2LW9ubHkta2V5LW5vdC1hLXNlY3JldC0wMDAwMDA=",
          "dGVzdC1vbmx5LWtleS0zMi1ieXRlcy0wMTIzNDU2Nzg=");

  /** Secret {@code app.booking.hash-secret} des profils local et test. */
  static final String PUBLISHED_BOOKING_SECRET = "exemple-non-secret-booking-hash-dev-et-tests";

  /** Profils où les valeurs de développement sont admises. */
  private static final Profiles DEVELOPMENT = Profiles.of("local", "test");

  DeploymentGuard(
      Environment environment,
      @Value("${app.crypto.key:}") String cryptoKey,
      @Value("${app.booking.hash-secret:}") String bookingSecret) {
    if (environment.acceptsProfiles(DEVELOPMENT)) {
      return;
    }
    List<String> published = publishedSecrets(cryptoKey, bookingSecret);
    if (!published.isEmpty()) {
      throw new IllegalStateException(
          "Valeur de développement publique hors des profils local et test : "
              + String.join(", ", published)
              + ". Définir une valeur propre à cet environnement.");
    }
  }

  /** Propriétés qui portent une valeur d'exemple publique. */
  static List<String> publishedSecrets(String cryptoKey, String bookingSecret) {
    List<String> published = new ArrayList<>();
    if (cryptoKey != null && PUBLISHED_CRYPTO_KEYS.contains(cryptoKey.trim())) {
      published.add("app.crypto.key");
    }
    if (bookingSecret != null && PUBLISHED_BOOKING_SECRET.equals(bookingSecret.trim())) {
      published.add("app.booking.hash-secret");
    }
    return published;
  }
}
