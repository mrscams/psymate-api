package com.psymate.identity.auth.controller;

import com.psymate.identity.api.AuthErrorScope;
import com.psymate.identity.auth.model.AccountLockedException;
import com.psymate.identity.auth.model.AccountNotSuspendedException;
import com.psymate.identity.auth.model.AccountSuspendedException;
import com.psymate.identity.auth.model.CurrentSessionException;
import com.psymate.identity.auth.model.EmailNotConfirmedException;
import com.psymate.identity.auth.model.FieldValidationException;
import com.psymate.identity.auth.model.InvalidCredentialsException;
import com.psymate.identity.auth.model.InvalidSecondFactorException;
import com.psymate.identity.auth.model.InvalidTokenException;
import com.psymate.identity.auth.model.PasswordChangeRequiredException;
import com.psymate.identity.auth.model.PasswordPolicyException;
import com.psymate.identity.auth.model.PasswordUnchangedException;
import com.psymate.identity.auth.model.SessionNotFoundException;
import com.psymate.identity.auth.model.TooManyRequestsException;
import com.psymate.identity.auth.model.TwoFactorStateException;
import com.psymate.identity.auth.service.AuthMessages;
import com.psymate.shared.problem.AdviceOrder;
import com.psymate.shared.problem.ErrorCode;
import com.psymate.shared.problem.ProblemMessages;
import com.psymate.shared.problem.Problems;
import jakarta.servlet.http.HttpServletRequest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Erreurs RFC 9457 (application/problem+json) avec errors[] par champ, limitées aux contrôleurs
 * d'authentification et à ceux qui portent AuthErrorScope (recours, M1-14b).
 */
@Order(AdviceOrder.MODULE)
@RestControllerAdvice(
    assignableTypes = {
      AuthController.class,
      TwoFactorController.class,
      MeSecurityController.class,
      AuthErrorScope.class
    })
class AuthExceptionHandler {

  private final AuthMessages messages;

  AuthExceptionHandler(AuthMessages messages) {
    this.messages = messages;
  }

  static ProblemDetail problem(HttpStatus status, String code, String title, String detail) {
    ProblemDetail pd = ProblemDetail.forStatusAndDetail(status, detail);
    pd.setTitle(title);
    pd.setProperty("code", code);
    return pd;
  }

  static Map<String, String> error(String field, String code, String message) {
    Map<String, String> m = new LinkedHashMap<>();
    m.put("field", field);
    m.put("code", code);
    m.put("message", message);
    return m;
  }

  @ExceptionHandler(MethodArgumentNotValidException.class)
  ResponseEntity<ProblemDetail> validation(MethodArgumentNotValidException ex, Locale locale) {
    List<Map<String, String>> errors = new ArrayList<>();
    for (FieldError fe : ex.getBindingResult().getFieldErrors()) {
      errors.add(error(fe.getField(), "INVALID_FIELD", fe.getDefaultMessage()));
    }
    ProblemDetail pd =
        problem(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "VALIDATION_FAILED",
            messages.get("error.validation.title", locale),
            messages.get("error.validation.detail", locale));
    pd.setProperty("errors", errors);
    return ResponseEntity.unprocessableContent().body(pd);
  }

  @ExceptionHandler(PasswordPolicyException.class)
  ResponseEntity<ProblemDetail> policy(PasswordPolicyException ex, Locale locale) {
    List<Map<String, String>> errors = new ArrayList<>();
    for (String code : ex.codes()) {
      errors.add(error("password", code, messages.get("error." + code, locale)));
    }
    ProblemDetail pd =
        problem(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "PASSWORD_POLICY",
            messages.get("error.validation.title", locale),
            messages.get("error.password.detail", locale));
    pd.setProperty("errors", errors);
    return ResponseEntity.unprocessableContent().body(pd);
  }

  @ExceptionHandler(InvalidCredentialsException.class)
  ResponseEntity<ProblemDetail> credentials(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.UNAUTHORIZED,
            "INVALID_CREDENTIALS",
            messages.get("error.credentials.title", locale),
            messages.get("error.credentials.detail", locale));
    return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(pd);
  }

  @ExceptionHandler(InvalidTokenException.class)
  ResponseEntity<ProblemDetail> token(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.GONE,
            "TOKEN_INVALID_OR_EXPIRED",
            messages.get("error.token.title", locale),
            messages.get("error.token.detail", locale));
    return ResponseEntity.status(HttpStatus.GONE).body(pd);
  }

  @ExceptionHandler(FieldValidationException.class)
  ResponseEntity<ProblemDetail> fields(FieldValidationException ex, Locale locale) {
    List<Map<String, String>> errors = new ArrayList<>();
    for (String[] e : ex.errors()) {
      errors.add(error(e[0], e[1], messages.get(e[2], locale)));
    }
    ProblemDetail pd =
        problem(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "VALIDATION_FAILED",
            messages.get("error.validation.title", locale),
            messages.get("error.validation.detail", locale));
    pd.setProperty("errors", errors);
    return ResponseEntity.unprocessableContent().body(pd);
  }

  @ExceptionHandler(AccountLockedException.class)
  ResponseEntity<ProblemDetail> locked(AccountLockedException ex, Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.LOCKED,
            "ACCOUNT_LOCKED",
            messages.get("error.locked.title", locale),
            messages.get("error.locked.detail", locale));
    pd.setProperty("retryAfterSeconds", ex.retryAfterSeconds());
    return ResponseEntity.status(HttpStatus.LOCKED)
        .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.retryAfterSeconds()))
        .body(pd);
  }

  /** Même réponse que le filtre de limitation de débit (shared.ratelimit). */
  @ExceptionHandler(TooManyRequestsException.class)
  ResponseEntity<ProblemDetail> tooManyRequests(
      TooManyRequestsException ex, HttpServletRequest request) {
    ProblemDetail pd =
        Problems.of(
            HttpStatus.TOO_MANY_REQUESTS,
            ErrorCode.RATE_LIMITED,
            Problems.titleOf(HttpStatus.TOO_MANY_REQUESTS),
            ProblemMessages.detail(
                ErrorCode.RATE_LIMITED,
                ProblemMessages.localeOf(request),
                Long.toString(ex.retryAfterSeconds())));
    pd.setProperty("retryAfterSeconds", ex.retryAfterSeconds());
    return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
        .header(HttpHeaders.RETRY_AFTER, Long.toString(ex.retryAfterSeconds()))
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .body(pd);
  }

  @ExceptionHandler(EmailNotConfirmedException.class)
  ResponseEntity<ProblemDetail> emailNotConfirmed(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.FORBIDDEN,
            "EMAIL_NOT_CONFIRMED",
            messages.get("error.emailPending.title", locale),
            messages.get("error.emailPending.detail", locale));
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(pd);
  }

  @ExceptionHandler(AccountSuspendedException.class)
  ResponseEntity<ProblemDetail> suspended(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.FORBIDDEN,
            "ACCOUNT_SUSPENDED",
            messages.get("error.suspended.title", locale),
            messages.get("error.suspended.detail", locale));
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(pd);
  }

  @ExceptionHandler(AccountNotSuspendedException.class)
  ResponseEntity<ProblemDetail> notSuspended(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.CONFLICT,
            "ACCOUNT_NOT_SUSPENDED",
            messages.get("error.notSuspended.title", locale),
            messages.get("error.notSuspended.detail", locale));
    return ResponseEntity.status(HttpStatus.CONFLICT).body(pd);
  }

  @ExceptionHandler(PasswordChangeRequiredException.class)
  ResponseEntity<ProblemDetail> passwordChangeRequired(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.FORBIDDEN,
            "PASSWORD_CHANGE_REQUIRED",
            messages.get("error.passwordChange.title", locale),
            messages.get("error.passwordChange.detail", locale));
    return ResponseEntity.status(HttpStatus.FORBIDDEN).body(pd);
  }

  @ExceptionHandler(PasswordUnchangedException.class)
  ResponseEntity<ProblemDetail> passwordUnchanged(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "VALIDATION_FAILED",
            messages.get("error.validation.title", locale),
            messages.get("error.validation.detail", locale));
    pd.setProperty(
        "errors",
        List.of(
            error(
                "newPassword",
                "PASSWORD_UNCHANGED",
                messages.get("error.PASSWORD_UNCHANGED", locale))));
    return ResponseEntity.unprocessableContent().body(pd);
  }

  @ExceptionHandler(InvalidSecondFactorException.class)
  ResponseEntity<ProblemDetail> secondFactor(InvalidSecondFactorException ex, Locale locale) {
    String code = "code".equals(ex.field()) ? "INVALID_CODE" : "INVALID_PASSWORD";
    ProblemDetail pd =
        problem(
            HttpStatus.UNPROCESSABLE_CONTENT,
            "VALIDATION_FAILED",
            messages.get("error.validation.title", locale),
            messages.get("error.validation.detail", locale));
    pd.setProperty(
        "errors", List.of(error(ex.field(), code, messages.get("error." + code, locale))));
    return ResponseEntity.unprocessableContent().body(pd);
  }

  @ExceptionHandler(TwoFactorStateException.class)
  ResponseEntity<ProblemDetail> twoFactorState(TwoFactorStateException ex, Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.CONFLICT,
            ex.code(),
            messages.get("error.twofactor.title", locale),
            messages.get("error." + ex.code(), locale));
    return ResponseEntity.status(HttpStatus.CONFLICT).body(pd);
  }

  @ExceptionHandler(SessionNotFoundException.class)
  ResponseEntity<ProblemDetail> sessionNotFound(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.NOT_FOUND,
            "SESSION_NOT_FOUND",
            messages.get("error.sessionNotFound.title", locale),
            messages.get("error.sessionNotFound.detail", locale));
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(pd);
  }

  @ExceptionHandler(CurrentSessionException.class)
  ResponseEntity<ProblemDetail> currentSession(Locale locale) {
    ProblemDetail pd =
        problem(
            HttpStatus.CONFLICT,
            "CURRENT_SESSION",
            messages.get("error.currentSession.title", locale),
            messages.get("error.currentSession.detail", locale));
    return ResponseEntity.status(HttpStatus.CONFLICT).body(pd);
  }
}
