package com.psymate.shared.validation;

import jakarta.validation.ConstraintValidator;
import jakarta.validation.ConstraintValidatorContext;
import java.util.regex.Pattern;

/** Évalue le motif de {@link BoundedPattern} seulement sur une valeur de longueur bornée. */
public final class BoundedPatternValidator
    implements ConstraintValidator<BoundedPattern, CharSequence> {

  private Pattern pattern;
  private int max;

  @Override
  public void initialize(BoundedPattern constraint) {
    if (constraint.max() < 0) {
      throw new IllegalArgumentException("BoundedPattern : max ne peut pas être négatif");
    }
    this.pattern = Pattern.compile(constraint.regexp());
    this.max = constraint.max();
  }

  @Override
  public boolean isValid(CharSequence value, ConstraintValidatorContext context) {
    if (value == null || value.length() > max) {
      return true;
    }
    return pattern.matcher(value).matches();
  }
}
