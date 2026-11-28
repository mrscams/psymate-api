package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** Chiffres du bandeau de la facturation (L5.4 {@code summary}). */
@Schema(
    description =
        "Chiffres de la facturation au jour de Europe/Paris. Montants en centimes d'euro"
            + " entiers.")
public record BillingSummaryDto(
    @Schema(description = "Mois courant (AAAA-MM), celui de collected.", example = "2026-11")
        String month,
    @Schema(
            description =
                "Encaissé dans le mois : paiements non annulés reçus ce mois, remboursements"
                    + " déduits.",
            format = "int64",
            example = "108000")
        long collected,
    @Schema(description = "Nombre de paiements non annulés reçus dans le mois.", example = "18")
        int paymentCount,
    @Schema(
            description = "Somme des restes dus des factures émises.",
            format = "int64",
            example = "24000")
        long outstanding,
    @Schema(description = "Nombre de factures émises avec un reste dû.", example = "4")
        int outstandingCount,
    @Schema(
            description = "Somme des restes dus des factures en retard.",
            format = "int64",
            example = "6000")
        long overdue,
    @Schema(description = "Nombre de factures en retard.", example = "1") int overdueCount,
    @Schema(
            description =
                "Jours de retard de la plus ancienne échéance dépassée. Null sans facture en"
                    + " retard.",
            example = "12")
        Integer oldestOverdueDays,
    @Schema(description = "Nombre de séances à facturer.", example = "7") int billableCount,
    @Schema(
            description = "Somme des tarifs des séances à facturer qui en ont un.",
            format = "int64",
            example = "42000")
        long billableAmount,
    @Schema(description = "Nombre de séances à facturer sans tarif.", example = "0")
        int billableWithoutRate) {}
