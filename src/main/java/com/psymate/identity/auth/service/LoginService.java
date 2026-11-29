package com.psymate.identity.auth.service;

import com.psymate.identity.auth.model.AccountLockedException;
import com.psymate.identity.auth.model.AccountNotSuspendedException;
import com.psymate.identity.auth.model.AccountState;
import com.psymate.identity.auth.model.AccountSuspendedException;
import com.psymate.identity.auth.model.EmailNotConfirmedException;
import com.psymate.identity.auth.model.InvalidCredentialsException;
import com.psymate.identity.auth.model.PasswordChangeRequiredException;
import com.psymate.identity.auth.model.PractitionerRow;
import com.psymate.identity.auth.model.TotpState;
import com.psymate.identity.auth.model.UserAgents;
import com.psymate.identity.auth.repository.PractitionerRepository;
import com.psymate.identity.auth.service.LoginAttemptLimiter.State;
import com.psymate.identity.auth.service.OtpVerifier.Kind;
import com.psymate.shared.web.IpAddresses;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Connexion durcie (F33, fiche 11). Le mot de passe est toujours vérifié (hachage factice si le
 * compte n'existe pas) : e-mail inconnu, mot de passe faux et code faux donnent la même réponse 401
 * en un temps comparable. Statuts et 2FA ne sont révélés qu'après un mot de passe correct.
 *
 * <p>Verrous (audit de novembre 2026, M-4, G Q106) : cinq échecs d'identifiants en 15 minutes
 * verrouillent la source (e-mail et adresse du client, IPv6 en /64) pendant 15 minutes, jamais le
 * compte pour les autres adresses ; cinq codes 2FA faux verrouillent cette étape pour le compte
 * entier, quelle que soit l'adresse, et ce verrou est écrit en base.
 */
@Service
public class LoginService {

  static final Set<String> SUSPENDED_STATUSES = Set.of("rejected", "suspended", "closed");

  /** Statuts qui donnent droit à un recours (fiche 27) : refus du dossier ou suspension. */
  static final Set<String> APPEALABLE_STATUSES = Set.of("rejected", "suspended");

  /** Résultat d'une tentative qui n'a pas échoué. */
  public sealed interface Outcome {
    record Authenticated(
        PractitionerRow practitioner, boolean recoveryCodeUsed, AccountState account)
        implements Outcome {}

    /** Mot de passe correct, 2FA active et code absent. */
    record OtpRequired() implements Outcome {}
  }

  private final PractitionerRepository practitioners;
  private final OtpVerifier otp;
  private final LoginAttemptLimiter limiter;
  private final PasswordEncoder encoder;
  private final Clock clock;
  private final String dummyHash;

  LoginService(
      PractitionerRepository practitioners,
      OtpVerifier otp,
      LoginAttemptLimiter limiter,
      PasswordEncoder encoder,
      Clock clock) {
    this.practitioners = practitioners;
    this.otp = otp;
    this.limiter = limiter;
    this.encoder = encoder;
    this.clock = clock;
    this.dummyHash = encoder.encode("psymate-timing-equalizer");
  }

  /**
   * Connexion avec l'appareil déduit de l'User-Agent (M10-06, {@link UserAgents#device}) : le
   * libellé, jamais l'en-tête brut, est consigné dans le détail de l'événement {@code login_ok}
   * pour la carte « Dernière connexion ». {@code device} peut être null.
   */
  public Outcome login(String email, String password, String otpInput, String ip, String device) {
    return authenticate(email, password, otpInput, ip, device, Mode.LOGIN);
  }

  /**
   * Vérification d'identifiants pour POST /api/auth/password/change : mêmes verrous, même hachage
   * factice, mêmes refus (EMAIL_NOT_CONFIRMED, ACCOUNT_SUSPENDED) et même 2FA que la connexion,
   * mais le drapeau mustChangePassword est ignoré (c'est précisément ce que l'appel lève) et aucune
   * connexion n'est journalisée.
   */
  public Outcome verifyForPasswordChange(
      String email, String password, String otpInput, String ip) {
    return authenticate(email, password, otpInput, ip, null, Mode.PASSWORD_CHANGE);
  }

  /**
   * Vérification d'identifiants pour POST /api/me/appeal (M1-14b) : mêmes verrous, même hachage
   * factice et même 2FA que la connexion, mais réservée aux comptes refusés ou suspendus (409
   * ACCOUNT_NOT_SUSPENDED sinon). Aucune connexion n'est journalisée, aucune session n'est ouverte.
   */
  Outcome verifyForAppeal(String email, String password, String otpInput, String ip) {
    return authenticate(email, password, otpInput, ip, null, Mode.APPEAL);
  }

  /** Usage des identifiants : connexion, changement de mot de passe ou recours. */
  private enum Mode {
    LOGIN,
    PASSWORD_CHANGE,
    APPEAL
  }

  private Outcome authenticate(
      String email, String password, String otpInput, String ip, String device, Mode mode) {
    String normalized = AuthService.normalizeEmail(email);
    String key = sourceKey(normalized, ip);

    Optional<Duration> locked = limiter.remainingLock(key);
    if (locked.isPresent()) {
      throw lockedException(locked.get());
    }

    Optional<PractitionerRow> found = practitioners.findByEmailNormalized(normalized);
    if (found.isEmpty()) {
      encoder.matches(password, dummyHash);
      throw failure(key, null, ip, "unknown_account");
    }
    PractitionerRow row = found.get();
    // Aucun verrou du compte n'est lu avant le mot de passe (audit de novembre 2026, M-4) : cinq
    // échecs depuis une adresse ne bloquent que cette adresse. Un verrou posé sur le compte entier
    // permettait à n'importe qui d'en écarter le titulaire, et distinguait un compte existant
    // (423 depuis une autre adresse) d'un compte inconnu (401).
    if (!encoder.matches(password, row.passwordHash())) {
      throw failure(key, row, ip, "bad_password");
    }

    // Mot de passe correct : les états du compte peuvent maintenant être révélés.
    if (PractitionerRow.EMAIL_PENDING.equals(row.verificationStatus())) {
      throw new EmailNotConfirmedException();
    }
    if (mode == Mode.APPEAL) {
      // Recours (M1-14b) : seuls les comptes refusés ou suspendus peuvent contester ; leurs
      // sessions sont déjà révoquées, la 2FA s'applique comme d'habitude.
      if (!APPEALABLE_STATUSES.contains(row.verificationStatus())) {
        throw new AccountNotSuspendedException();
      }
    } else if (SUSPENDED_STATUSES.contains(row.verificationStatus())) {
      revokeSessions(row, ip);
      throw new AccountSuspendedException();
    }
    if (mode == Mode.LOGIN && row.mustChangePassword()) {
      throw new PasswordChangeRequiredException();
    }

    TotpState state = otp.state(row.id());
    boolean recoveryUsed = false;
    if (state.enabled()) {
      if (otpInput == null || otpInput.isBlank()) {
        return new Outcome.OtpRequired();
      }
      // Les codes faux se comptent sur le compte, quelle que soit l'adresse : cette étape n'est
      // atteinte qu'avec le bon mot de passe, donc un tiers ne peut pas déclencher ce verrou, et
      // six chiffres ne se devinent pas en changeant d'adresse. Le verrou écrit en base survit à
      // un redémarrage.
      Optional<Duration> otpLocked = otpLock(row.id());
      if (otpLocked.isPresent()) {
        throw lockedException(otpLocked.get());
      }
      Kind kind = otp.consume(row.id(), state, otpInput);
      if (kind == Kind.NONE) {
        throw otpFailure(row, ip);
      }
      recoveryUsed = kind == Kind.RECOVERY;
    }

    Instant now = clock.instant();
    limiter.reset(key);
    limiter.reset(otpKey(row.id()));
    practitioners.resetFailedLogins(row.id());
    if (recoveryUsed) {
      practitioners.insertSecurityEvent(row.id(), "recovery_code_used", ip, null, now);
    }
    if (mode == Mode.LOGIN) {
      practitioners.recordLoginOk(row.id(), ip, device, now);
    }
    // Construit depuis ce qui est déjà lu : aucune requête de plus pour la réponse de connexion.
    AccountState account = new AccountState(row.role(), state.enabled(), row.mustChangePassword());
    return new Outcome.Authenticated(row, recoveryUsed, account);
  }

  /** Clé d'une source : e-mail normalisé et adresse du client (IPv6 ramenée à son /64). */
  static String sourceKey(String normalizedEmail, String ip) {
    return normalizedEmail + "|" + IpAddresses.subnetKey(ip);
  }

  private static String otpKey(UUID practitionerId) {
    return "login-otp:" + practitionerId;
  }

  /** Verrou des codes 2FA du compte : compteur en mémoire, puis {@code locked_until} en base. */
  private Optional<Duration> otpLock(UUID practitionerId) {
    Optional<Duration> inMemory = limiter.remainingLock(otpKey(practitionerId));
    if (inMemory.isPresent()) {
      return inMemory;
    }
    Instant now = clock.instant();
    return practitioners
        .lockedUntil(practitionerId)
        .filter(now::isBefore)
        .map(until -> Duration.between(now, until));
  }

  /** Code 2FA faux : compteur du compte, verrou reflété en base, événements. */
  private RuntimeException otpFailure(PractitionerRow row, String ip) {
    State state = limiter.recordFailure(otpKey(row.id()));
    Instant now = clock.instant();
    boolean nowLocked = state.locked(now);
    practitioners.recordFailedLogin(row.id(), state.failures(), state.lockedUntil());
    practitioners.insertSecurityEvent(
        row.id(), "login_failed", ip, "{\"reason\":\"bad_otp\"}", now);
    if (nowLocked) {
      practitioners.insertSecurityEvent(
          row.id(),
          "locked",
          ip,
          "{\"scope\":\"account\",\"failures\":"
              + state.failures()
              + ",\"until\":\""
              + state.lockedUntil()
              + "\"}",
          now);
    }
    return nowLocked
        ? lockedException(Duration.between(now, state.lockedUntil()))
        : new InvalidCredentialsException();
  }

  /**
   * Échec d'identifiants : compteur de la source, événements ; 423 si le seuil est atteint. Le
   * nombre d'échecs est reflété sur le compte pour l'audit, sans verrou : {@code locked_until}
   * n'est écrit que par le verrou des codes 2FA.
   */
  private RuntimeException failure(String key, PractitionerRow row, String ip, String reason) {
    State state = limiter.recordFailure(key);
    Instant now = clock.instant();
    boolean nowLocked = state.locked(now);
    if (row != null) {
      practitioners.recordFailedAttempts(row.id(), state.failures());
      practitioners.insertSecurityEvent(
          row.id(), "login_failed", ip, "{\"reason\":\"" + reason + "\"}", now);
      if (nowLocked) {
        practitioners.insertSecurityEvent(
            row.id(),
            "locked",
            ip,
            // scope source : seule l'adresse fautive est verrouillée, pas le compte.
            "{\"scope\":\"source\",\"failures\":"
                + state.failures()
                + ",\"until\":\""
                + state.lockedUntil()
                + "\"}",
            now);
      }
    }
    return nowLocked
        ? lockedException(Duration.between(now, state.lockedUntil()))
        : new InvalidCredentialsException();
  }

  private static AccountLockedException lockedException(Duration remaining) {
    return new AccountLockedException(Math.max(1, remaining.toSeconds()));
  }

  private void revokeSessions(PractitionerRow row, String ip) {
    int n = practitioners.deleteSessionsCount(row.id());
    practitioners.insertSecurityEvent(
        row.id(),
        "session_revoked",
        ip,
        "{\"reason\":\"" + row.verificationStatus() + "\",\"count\":" + n + "}",
        clock.instant());
  }
}
