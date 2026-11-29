package com.psymate.identity.auth.model;

/**
 * Plafond d'une règle de {@code app.rate-limits.rules} atteint dans un service (audit de novembre
 * 2026, M-3) : 429 RATE_LIMITED avec Retry-After, même corps que le filtre de limitation.
 */
public class TooManyRequestsException extends RuntimeException {
  private final long retryAfterSeconds;

  public TooManyRequestsException(long retryAfterSeconds) {
    super("rate limited");
    this.retryAfterSeconds = retryAfterSeconds;
  }

  public long retryAfterSeconds() {
    return retryAfterSeconds;
  }
}
