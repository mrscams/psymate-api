package com.psymate.billing;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;

/**
 * Horloge injectée des IT des paiements et des chiffres (M15-10) : l'heure réelle, ou un instant
 * épinglé par le test. Contrairement aux horloges de test d'autres modules, {@link Clock#withZone}
 * garde l'instant épinglé et change vraiment de fuseau : le jour de Europe/Paris que lit la
 * facturation ({@code LocalDate.now(clock.withZone(Europe/Paris))}) est le vrai jour de Paris de
 * l'instant, si bien qu'un test peut se placer à 23 h 30 puis à 0 h 30, heure de Paris. Le test
 * relâche l'horloge après lui.
 */
@TestConfiguration(proxyBeanMethods = false)
public class BillingTestClock {

  /** Heure réelle, ou instant épinglé ; partagée entre toutes ses vues par fuseau. */
  public static class PinnableClock extends Clock {
    private final AtomicReference<Instant> pinned;
    private final ZoneId zone;

    public PinnableClock() {
      this(new AtomicReference<>(), ZoneOffset.UTC);
    }

    private PinnableClock(AtomicReference<Instant> pinned, ZoneId zone) {
      this.pinned = pinned;
      this.zone = zone;
    }

    /** L'application voit désormais cet instant. */
    public void pin(Instant instant) {
      pinned.set(instant);
    }

    /** Retour à l'heure réelle. */
    public void release() {
      pinned.set(null);
    }

    @Override
    public ZoneId getZone() {
      return zone;
    }

    @Override
    public Clock withZone(ZoneId zone) {
      return new PinnableClock(pinned, zone);
    }

    @Override
    public Instant instant() {
      Instant at = pinned.get();
      return at != null ? at : Instant.now();
    }
  }

  @Bean
  @Primary
  PinnableClock billingTestClock() {
    return new PinnableClock();
  }
}
