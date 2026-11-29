package com.psymate.identity.audit;

import com.psymate.identity.repository.SecurityEventJpaRepository;
import com.psymate.shared.startup.DeploymentGuard;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Hors développement, l'application ne tourne pas avec un rôle PostgreSQL capable de réécrire le
 * journal (audit de novembre 2026, M-8, G Q109). Les tables en ajout seul ({@code security_event},
 * {@code entry_version}, {@code patient_version}, {@code verification_decision}, {@code
 * document_access_log}) ne le sont que par des {@code REVOKE UPDATE, DELETE} adressés au rôle
 * {@code psymate_app} : connectée en propriétaire des tables, l'application les contourne. Le
 * déploiement donne donc {@code spring.datasource.*} au rôle applicatif et {@code
 * spring.flyway.user} au propriétaire.
 *
 * <p>Le contrôle tourne une fois tous les beans créés (les migrations sont donc appliquées), avant
 * l'ouverture du port et le lancement des tâches planifiées : un échec arrête le démarrage.
 */
@Component
public class AppendOnlyRoleCheck implements SmartInitializingSingleton {

  private final Environment environment;
  private final SecurityEventJpaRepository events;

  public AppendOnlyRoleCheck(Environment environment, SecurityEventJpaRepository events) {
    this.environment = environment;
    this.events = events;
  }

  @Override
  public void afterSingletonsInstantiated() {
    if (DeploymentGuard.isDevelopment(environment)) {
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
