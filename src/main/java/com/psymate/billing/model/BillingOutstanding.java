package com.psymate.billing.model;

import java.time.LocalDate;

/**
 * Restes dus des factures émises d'un praticien, ou d'un de ses patients (M15-10, L5.4 {@code
 * summary} et {@code patients/{id}/billing}), calculés en SQL au jour de Europe/Paris : factures
 * ({@code kind = invoice}) à l'état {@code issued} dont le reste dû ({@code total − payé −
 * crédité}) est positif ; en retard si l'échéance effective précède aujourd'hui (G Q88).
 *
 * @param outstandingCents somme des restes dus, en centimes
 * @param outstandingCount nombre de factures avec un reste dû
 * @param overdueCents somme des restes dus des factures en retard
 * @param overdueCount nombre de factures en retard
 * @param oldestOverdueDays jours de retard de la plus ancienne échéance dépassée, null sans retard
 * @param earliestDueOn échéance la plus proche (la plus ancienne, retard compris) d'une facture
 *     avec un reste dû, null sans reste dû
 */
public record BillingOutstanding(
    long outstandingCents,
    int outstandingCount,
    long overdueCents,
    int overdueCount,
    Integer oldestOverdueDays,
    LocalDate earliestDueOn) {}
