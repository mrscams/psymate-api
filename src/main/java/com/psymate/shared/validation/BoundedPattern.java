package com.psymate.shared.validation;

import static java.lang.annotation.ElementType.ANNOTATION_TYPE;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

import jakarta.validation.Constraint;
import jakarta.validation.Payload;
import java.lang.annotation.Documented;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;

/**
 * Motif appliqué seulement aux valeurs d'au plus {@link #max} caractères (audit de novembre 2026,
 * M-2). Jakarta Validation évalue toutes les contraintes d'un champ, sans ordre : un
 * {@code @Pattern} posé à côté d'un {@code @Size} est donc aussi évalué sur une valeur de plusieurs
 * dizaines de kilo-octets, et un motif qui revient en arrière y prend un temps quadratique. Ici,
 * une valeur plus longue que {@code max} n'est pas lue par le motif : elle est valide pour cette
 * contrainte, et c'est le {@code @Size} du même champ qui la refuse.
 *
 * <p>À utiliser à la place de {@code @Pattern} sur tout champ de texte libre dont le motif contient
 * une répétition non bornée. {@code null} est valide, comme pour {@code @Pattern}.
 */
@Documented
@Constraint(validatedBy = BoundedPatternValidator.class)
@Target({METHOD, FIELD, ANNOTATION_TYPE, PARAMETER})
@Retention(RUNTIME)
public @interface BoundedPattern {

  /** Expression régulière que la valeur entière doit respecter. */
  String regexp();

  /** Longueur au-delà de laquelle le motif n'est pas évalué (celle du {@code @Size} du champ). */
  int max();

  String message() default "{jakarta.validation.constraints.Pattern.message}";

  Class<?>[] groups() default {};

  Class<? extends Payload>[] payload() default {};
}
