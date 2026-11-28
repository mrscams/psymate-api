package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.ArraySchema;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;

/**
 * Avoir sur une facture émise (POST /api/invoices/{id}/credit-notes, L5.3 ; G Q89, Q91) : portée
 * ({@code full} : toutes les lignes encore non créditées ; {@code lines} : les lignes données,
 * entières), motif, et numéro attendu ({@code nextCreditNoteNumber} des réglages) : s'il n'est plus
 * le suivant, rien n'est émis (409 CREDIT_NOTE_NUMBER_CHANGED). Tout autre champ est refusé
 * (UNKNOWN_FIELD).
 */
@Schema(
    description =
        "Avoir sur une facture émise : portée, lignes annulées, motif et numéro attendu. Tout autre"
            + " champ est refusé (UNKNOWN_FIELD).")
public record CreateCreditNoteRequest(
    @Schema(
            description =
                "full : toutes les lignes encore non créditées ; lines : les lignes de lineIds,"
                    + " entières.",
            allowableValues = {"full", "lines"},
            example = "lines",
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank
        @Pattern(regexp = "full|lines")
        String scope,
    @ArraySchema(
            arraySchema =
                @Schema(
                    description =
                        "Portée lines : identifiants des lignes de la facture à annuler (1 à 300,"
                            + " sans doublon, aucune déjà créditée). Portée full : absent, null ou"
                            + " vide."),
            maxItems = 300)
        @Size(max = 300)
        List<@NotNull UUID> lineIds,
    @Schema(
            description =
                "Motif : session_cancelled (séance annulée), wrong_amount (montant erroné),"
                    + " wrong_recipient (erreur de destinataire), other (reasonText obligatoire).",
            allowableValues = {"session_cancelled", "wrong_amount", "wrong_recipient", "other"},
            example = "session_cancelled",
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank
        @Pattern(regexp = "session_cancelled|wrong_amount|wrong_recipient|other")
        String reasonCode,
    @Schema(
            description =
                "Texte du motif, imprimé sur l'avoir, 300 caractères au plus ; obligatoire avec"
                    + " other (REASON_TEXT_REQUIRED).",
            maxLength = 300)
        @Size(max = 300)
        String reasonText,
    @Schema(
            description =
                "Numéro d'avoir que le praticien a vu (numbering.nextCreditNoteNumber des"
                    + " réglages). S'il n'est plus le suivant de la suite : 409"
                    + " CREDIT_NOTE_NUMBER_CHANGED, rien n'est émis.",
            example = "AV-2026-0001",
            maxLength = 30,
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank
        @Size(max = 30)
        String expectedNumber) {}
