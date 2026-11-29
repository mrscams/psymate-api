package com.psymate.shared.validation;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

import com.psymate.agenda.dto.CreateBookingRequest;
import com.psymate.agenda.dto.GuestRequest;
import jakarta.validation.ConstraintViolation;
import jakarta.validation.Validation;
import jakarta.validation.Validator;
import jakarta.validation.ValidatorFactory;
import jakarta.validation.constraints.Size;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Audit de novembre 2026, M-2 : un motif n'est jamais évalué sur une valeur plus longue que la
 * taille admise du champ, donc une valeur de 80 ko ne retient plus un fil pendant des dizaines de
 * secondes.
 */
class BoundedPatternTest {

  /** Valeurs qui coûtaient un temps quadratique aux motifs de l'e-mail et du téléphone. */
  private static final String HOSTILE_EMAIL = "a@" + "a.".repeat(40_000) + "@";

  private static final String HOSTILE_PHONE = "1".repeat(80_000) + "x";

  private static final Duration FAST = Duration.ofSeconds(2);

  private static ValidatorFactory factory;
  private static Validator validator;

  @BeforeAll
  static void validator() {
    factory = Validation.buildDefaultValidatorFactory();
    validator = factory.getValidator();
  }

  @AfterAll
  static void close() {
    factory.close();
  }

  private record Sample(
      @Size(max = 10) @BoundedPattern(regexp = "[a-z]+", max = 10, message = "INVALID_FORMAT")
          String value) {}

  private static Set<String> messages(Set<? extends ConstraintViolation<?>> violations) {
    return violations.stream().map(ConstraintViolation::getMessage).collect(Collectors.toSet());
  }

  @Test
  void aValueWithinTheBoundIsCheckedAgainstThePattern() {
    assertThat(validator.validate(new Sample("abc"))).isEmpty();
    assertThat(validator.validate(new Sample(null))).isEmpty();
    assertThat(messages(validator.validate(new Sample("abc1")))).containsExactly("INVALID_FORMAT");
    assertThat(messages(validator.validate(new Sample("0123456789"))))
        .containsExactly("INVALID_FORMAT");
  }

  @Test
  void aValueBeyondTheBoundIsLeftToTheSizeConstraint() {
    Set<ConstraintViolation<Sample>> violations = validator.validate(new Sample("0123456789A"));

    assertThat(violations).hasSize(1);
    assertThat(violations.iterator().next().getConstraintDescriptor().getAnnotation())
        .isInstanceOf(Size.class);
  }

  @Test
  void anOversizedGuestEmailOrPhoneIsRefusedAtOnce() {
    GuestRequest guest = new GuestRequest("Sara", "Benali", HOSTILE_PHONE, HOSTILE_EMAIL);

    Set<ConstraintViolation<GuestRequest>> violations =
        assertTimeoutPreemptively(FAST, () -> validator.validate(guest));

    assertThat(violations).hasSize(2);
    assertThat(violations)
        .allSatisfy(
            v -> assertThat(v.getConstraintDescriptor().getAnnotation()).isInstanceOf(Size.class));
  }

  @Test
  void anOversizedBookingEmailOrPhoneIsRefusedAtOnce() {
    Set<ConstraintViolation<CreateBookingRequest>> email =
        assertTimeoutPreemptively(
            FAST,
            () -> validator.validateValue(CreateBookingRequest.class, "email", HOSTILE_EMAIL));
    Set<ConstraintViolation<CreateBookingRequest>> phone =
        assertTimeoutPreemptively(
            FAST,
            () -> validator.validateValue(CreateBookingRequest.class, "phone", HOSTILE_PHONE));

    assertThat(email).hasSize(1);
    assertThat(phone).hasSize(1);
  }

  @Test
  void theWorstValueOfAdmittedLengthStaysFast() {
    String email = "a@" + "a.".repeat(158) + "@";
    String phone = "1".repeat(29) + "x";
    GuestRequest guest = new GuestRequest("Sara", "Benali", phone, email);

    Set<ConstraintViolation<GuestRequest>> violations =
        assertTimeoutPreemptively(FAST, () -> validator.validate(guest));

    assertThat(messages(violations)).containsExactly(GuestRequest.INVALID_FORMAT);
    assertThat(violations).hasSize(2);
  }
}
