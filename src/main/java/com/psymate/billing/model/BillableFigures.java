package com.psymate.billing.model;

/**
 * Séances à facturer ({@code pending}) d'un praticien ou d'un patient, chiffrées selon G Q87
 * (M15-10, L5.4 {@code summary} et {@code patients/{id}/billing}).
 *
 * @param count nombre de séances à facturer
 * @param amountCents somme des tarifs des séances qui en ont un, en centimes
 * @param withoutRate nombre de séances sans tarif ({@code rateSource = none})
 */
public record BillableFigures(int count, long amountCents, int withoutRate) {}
