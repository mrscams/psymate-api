package com.psymate.identity.audit;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.psymate.identity.repository.SecurityEventJpaRepository;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Audit de novembre 2026, M-8 : hors développement, le démarrage s'arrête si le rôle PostgreSQL de
 * l'application peut réécrire le journal. Le contrôle est rejoué contre une vraie base par
 * IdentityAppRoleIT (rôle applicatif) et IdentityPersistenceIT (propriétaire).
 */
class AppendOnlyRoleCheckTest {

  private final SecurityEventJpaRepository events = mock(SecurityEventJpaRepository.class);

  private AppendOnlyRoleCheck check(String... profiles) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(profiles);
    return new AppendOnlyRoleCheck(environment, events);
  }

  @Test
  void anOwnerRoleStopsTheStartupOutsideDevelopment() {
    when(events.currentRoleCanRewriteSecurityEvents()).thenReturn(true);

    for (String[] profiles :
        new String[][] {{"prod"}, {"prod", "cli"}, {}, {"prod", "local"}, {"cli"}}) {
      assertThatThrownBy(() -> check(profiles).afterSingletonsInstantiated())
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("security_event")
          .hasMessageContaining("spring.flyway.user");
    }
  }

  @Test
  void theApplicationRoleStarts() {
    when(events.currentRoleCanRewriteSecurityEvents()).thenReturn(false);

    assertThatCode(() -> check("prod").afterSingletonsInstantiated()).doesNotThrowAnyException();
  }

  @Test
  void developmentIsNotChecked() {
    check("local").afterSingletonsInstantiated();
    check("test").afterSingletonsInstantiated();
    check("local", "cli").afterSingletonsInstantiated();

    verifyNoInteractions(events);
  }
}
