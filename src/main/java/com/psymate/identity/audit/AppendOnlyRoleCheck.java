package com.psymate.identity.audit;

import com.psymate.identity.repository.SecurityEventJpaRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

/**
 * Hors des profils {@code local} et {@code test}, l'application ne tourne pas avec un rôle
 * PostgreSQL capable de réécrire le journal (audit de novembre 2026, M-8, G Q109). Les tables en
 * ajout seul ({@code security_event}, {@code entry_version}, {@code patient_version}, {@code
 * verification_decision}, {@code document_access_log}) ne le sont que par des {@code REVOKE UPDATE,
 * DELETE} adressés au rôle {@code psymate_app} : connectée en propriétaire des tables,
 * l'application les contourne. Le déploiement donne donc {@code spring.datasource.*} au rôle
 * applicatif et {@code spring.flyway.user} au propriétaire.
 *
 * <p>Le contrôle tourne une fois les migrations appliquées, avant tout autre lanceur (dont la
 * création du premier administrateur du profil cli) ; un échec arrête l'application.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
class AppendOnlyRoleCheck implements ApplicationRunner {

  private static final Profiles DEVELOPMENT = Profiles.of("local", "test");

  private final Environment environment;
  private final SecurityEventJpaRepository events;

  AppendOnlyRoleCheck(Environment environment, SecurityEventJpaRepository events) {
    this.environment = environment;
    this.events = events;
  }

  @Override
  public void run(ApplicationArguments args) {
    if (environment.acceptsProfiles(DEVELOPMENT)) {
      return;
    }
    if (events.currentRoleCanRewriteSecurityEvents()) {
      throw new IllegalStateException(
          "Le rôle PostgreSQL de l'application peut modifier ou supprimer security_event : les"
              + " tables en ajout seul ne sont protégées que pour le rôle psymate_app. Donner"
              + " spring.datasource.* au rôle applicatif et spring.flyway.user au propriétaire.");
    }
  }
}
