package com.psymate.identity.audit;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.psymate.identity.repository.SecurityEventJpaRepository;
import org.junit.jupiter.api.Test;
import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.mock.env.MockEnvironment;

/**
 * Audit de novembre 2026, M-8 : hors des profils local et test, l'application s'arrête si son rôle
 * PostgreSQL peut réécrire le journal. La lecture du privilège elle-même est vérifiée contre une
 * vraie base par IdentityAppRoleIT (rôle applicatif) et IdentityPersistenceIT (propriétaire).
 */
class AppendOnlyRoleCheckTest {

  private final SecurityEventJpaRepository events = mock(SecurityEventJpaRepository.class);

  private AppendOnlyRoleCheck check(String... profiles) {
    MockEnvironment environment = new MockEnvironment();
    environment.setActiveProfiles(profiles);
    return new AppendOnlyRoleCheck(environment, events);
  }

  @Test
  void anOwnerRoleStopsTheApplicationOutsideLocalAndTest() {
    when(events.currentRoleCanRewriteSecurityEvents()).thenReturn(true);

    for (String[] profiles : new String[][] {{"prod"}, {"prod", "cli"}, {}}) {
      assertThatThrownBy(() -> check(profiles).run(new DefaultApplicationArguments()))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("security_event")
          .hasMessageContaining("spring.flyway.user");
    }
  }

  @Test
  void theApplicationRoleStarts() {
    when(events.currentRoleCanRewriteSecurityEvents()).thenReturn(false);

    assertThatCode(() -> check("prod").run(new DefaultApplicationArguments()))
        .doesNotThrowAnyException();
  }

  @Test
  void localAndTestAreNotChecked() throws Exception {
    check("local").run(new DefaultApplicationArguments());
    check("test").run(new DefaultApplicationArguments());
    check("local", "cli").run(new DefaultApplicationArguments());

    verifyNoInteractions(events);
  }
}
