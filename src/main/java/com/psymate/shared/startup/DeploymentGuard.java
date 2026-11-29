package com.psymate.shared.startup;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Refuse de démarrer hors développement avec un réglage qui ne vaut que sur un poste de
 * développement (audit de novembre 2026, M-8, G Q109).
 *
 * <ul>
 *   <li>Un secret d'exemple de {@code application.yml}. Ces valeurs sont publiques : elles sont
 *       dans le dépôt et son historique. Avec elles, {@code app.crypto.key} ne protège plus les
 *       secrets TOTP, les justificatifs, les exports, les IBAN ni les URL signées, et {@code
 *       app.booking.hash-secret} ne protège plus l'empreinte des adresses des demandeurs.
 *   <li>{@code server.forward-headers-strategy} absent. Les limites de débit par IP et le verrou de
 *       connexion par source lisent l'adresse de la connexion : derrière un proxy qui n'est pas
 *       déclaré, tous les clients ont la même, donc dix inscriptions par heure pour tout le produit
 *       et un verrou de connexion qui redevient commun à toutes les adresses. La valeur est à poser
 *       explicitement : {@code framework} ou {@code native} derrière un proxy, {@code none} pour
 *       une exposition directe.
 * </ul>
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

  /** Profils de développement, et le profil cli qui peut les accompagner ({@code make admin}). */
  private static final Set<String> DEVELOPMENT = Set.of("local", "test");

  private static final String CLI = "cli";

  DeploymentGuard(
      Environment environment,
      @Value("${app.crypto.key:}") String cryptoKey,
      @Value("${app.booking.hash-secret:}") String bookingSecret,
      @Value("${server.forward-headers-strategy:}") String forwardHeadersStrategy) {
    if (isDevelopment(environment)) {
      return;
    }
    List<String> published = publishedSecrets(cryptoKey, bookingSecret);
    if (!published.isEmpty()) {
      throw new IllegalStateException(
          "Valeur de développement publique hors des profils local et test : "
              + String.join(", ", published)
              + ". Définir une valeur propre à cet environnement.");
    }
    if (forwardHeadersStrategy == null || forwardHeadersStrategy.isBlank()) {
      throw new IllegalStateException(
          "server.forward-headers-strategy est à poser explicitement hors des profils local et"
              + " test : framework ou native derrière un proxy, none pour une exposition directe."
              + " Les limites par IP et le verrou de connexion en dépendent.");
    }
  }

  /**
   * Vrai si l'application tourne en développement : profil {@code local} ou {@code test}, seul ou
   * avec {@code cli}. Mêlé à un autre profil ({@code prod,local}), ce n'est plus du développement :
   * un profil de développement ajouté par erreur à un déploiement ne lève pas les gardes.
   */
  public static boolean isDevelopment(Environment environment) {
    List<String> active = List.of(environment.getActiveProfiles());
    return active.stream().anyMatch(DEVELOPMENT::contains)
        && active.stream().allMatch(p -> DEVELOPMENT.contains(p) || CLI.equals(p));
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
