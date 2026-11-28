package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * Envoi d'une facture ou d'un avoir par e-mail (POST /api/invoices/{id}/send, L5.3 ; G Q94) :
 * destinataire, objet et message validés par le praticien (le modèle des réglages, modifié ou non),
 * nature du modèle. L'adresse est contrôlée par le service (EMAIL_INVALID, y compris absente), pas
 * par Jakarta. Tout autre champ est refusé (UNKNOWN_FIELD).
 */
@Schema(
    description =
        "Envoi par e-mail : destinataire, objet, message et modèle utilisé. Tout autre champ est"
            + " refusé (UNKNOWN_FIELD).")
public record SendInvoiceRequest(
    @Schema(
            description =
                "Adresse du destinataire, une seule, 320 caractères au plus (EMAIL_INVALID sinon,"
                    + " ou si elle est absente).",
            example = "patient@example.test",
            maxLength = 320,
            requiredMode = Schema.RequiredMode.REQUIRED)
        String to,
    @Schema(
            description =
                "Objet, 200 caractères au plus, sur une seule ligne. Les variables {numéro},"
                    + " {montant}, {reste dû} et {échéance} sont remplacées à l'envoi.",
            example = "Facture {numéro}",
            maxLength = 200,
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank
        @Size(max = 200)
        String subject,
    @Schema(
            description =
                "Message, 5 000 caractères au plus, envoyé tel quel en texte brut (variables"
                    + " remplacées), sans rien d'autre que le PDF joint.",
            maxLength = 5000,
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank
        @Size(max = 5000)
        String body,
    @Schema(
            description =
                "Modèle de départ : invoice (envoi) ou reminder (relance) ; inscrit dans"
                    + " l'historique.",
            allowableValues = {"invoice", "reminder"},
            example = "invoice",
            requiredMode = Schema.RequiredMode.REQUIRED)
        @NotBlank
        @Pattern(regexp = "invoice|reminder")
        String template) {}
