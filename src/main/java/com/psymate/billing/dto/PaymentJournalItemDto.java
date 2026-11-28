package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;

/** Élément du journal des paiements (L5.4 : {@code Payment + { patient, partial }}). */
@Schema(
    description =
        "Paiement ou remboursement du journal, avec son patient et partial. Montant en centimes"
            + " d'euro entiers, toujours positif (un remboursement se reconnaît à kind).")
public record PaymentJournalItemDto(
    @Schema(description = "Identifiant du paiement.") UUID id,
    @Schema(description = "Facture payée (ou avoir remboursé).") UUID invoiceId,
    @Schema(
            description = "Numéro de la facture (ou de l'avoir d'un remboursement).",
            example = "F-2026-0042")
        String invoiceNumber,
    @Schema(
            description = "Nature : payment ou refund.",
            allowableValues = {"payment", "refund"})
        String kind,
    @Schema(description = "Mode : cash, cheque, transfer, card ou other.", example = "transfer")
        String mode,
    @Schema(description = "Montant en centimes.", format = "int64", example = "6000") long amount,
    @Schema(description = "Date de réception (AAAA-MM-JJ).") LocalDate receivedOn,
    @Schema(description = "Référence (numéro de chèque…). Null sans référence.") String reference,
    @Schema(description = "Note. Null sans note.") String note,
    @Schema(description = "Instant d'annulation, ISO 8601 UTC. Null si le paiement vaut.")
        Instant cancelledAt,
    @Schema(description = "Patient de la facture.") BillingPatientRefDto patient,
    @Schema(
            description =
                "true : paiement qui ne solde pas la facture (montant inférieur à ce qui restait"
                    + " dû juste avant lui : total moins avoirs moins les paiements non annulés"
                    + " reçus avant lui). Toujours false pour un remboursement.")
        boolean partial) {}
