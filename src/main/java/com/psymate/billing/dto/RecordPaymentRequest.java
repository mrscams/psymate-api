package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;
import java.time.LocalDate;

/**
 * Paiement reçu sur une facture émise, ou remboursement versé sur un avoir (POST
 * /api/invoices/{id}/payments, L5.4) : montant entier en centimes, au plus le reste dû (ou le
 * remboursement encore dû) ; mode accepté par les réglages ({@code other} toujours) pour un
 * paiement ; date de réception pas dans le futur (au jour de Europe/Paris).
 */
@Schema(
    description =
        "Paiement reçu (facture émise) ou remboursement versé (avoir avec un remboursement dû)."
            + " Tout autre champ est refusé (UNKNOWN_FIELD).")
public record RecordPaymentRequest(
    @Schema(
            description =
                "Montant en centimes, entier strictement positif, au plus le reste dû de la"
                    + " facture (ou le remboursement encore dû de l'avoir).",
            format = "int64",
            example = "6000",
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull
        @Positive
        Long amount,
    @Schema(
            description =
                "Mode : transfer, cheque, cash, card ou other ; pour un paiement, un mode accepté"
                    + " par les réglages, other toujours (MODE_NOT_ACCEPTED sinon).",
            allowableValues = {"transfer", "cheque", "cash", "card", "other"},
            example = "cheque",
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank
        @Pattern(regexp = "transfer|cheque|cash|card|other")
        String mode,
    @Schema(
            description = "Date de réception (AAAA-MM-JJ), aujourd'hui au plus tard.",
            example = "2026-11-28",
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotNull
        LocalDate receivedOn,
    @Schema(
            description =
                "Référence (numéro de chèque, libellé du virement), 120 caractères au plus.",
            maxLength = 120)
        @Size(max = 120)
        String reference,
    @Schema(
            description =
                "Note pour le praticien, 500 caractères au plus ; n'apparaît sur aucun document.",
            maxLength = 500)
        @Size(max = 500)
        String note) {}
