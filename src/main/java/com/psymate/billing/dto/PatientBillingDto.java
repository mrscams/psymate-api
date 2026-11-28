package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.time.LocalDate;

/** Facturation d'un patient, pour sa fiche (L5.4 {@code patients/{id}/billing}). */
@Schema(
    description =
        "Où en est la facturation d'un patient. Montants en centimes d'euro entiers ; retard au"
            + " jour de Europe/Paris.")
public record PatientBillingDto(
    @Schema(description = "Le patient.") BillingPatientRefDto patient,
    @Schema(
            description = "Somme des restes dus de ses factures émises.",
            format = "int64",
            example = "6000")
        long balanceDue,
    @Schema(description = "Nombre de ses factures émises avec un reste dû.", example = "1")
        int dueInvoiceCount,
    @Schema(
            description =
                "Échéance la plus proche d'une facture avec un reste dû (la plus ancienne, donc"
                    + " une échéance passée si une facture est en retard). Null sans reste dû.")
        LocalDate nextDueOn,
    @Schema(description = "Nombre de ses séances à facturer.", example = "2") int billableCount,
    @Schema(
            description =
                "Tarif commun en centimes : son tarif, sinon le prix de la prestation par défaut."
                    + " Null si rateSource vaut none.",
            format = "int32",
            example = "6000")
        Integer rate,
    @Schema(
            description =
                "Origine du tarif : patient, service ou none (session n'apparaît pas ici : aucun"
                    + " montant fixé sur une séance n'entre dans le tarif commun).",
            allowableValues = {"session", "patient", "service", "none"})
        String rateSource,
    @Schema(description = "Destinataire par défaut d'une nouvelle facture.")
        PatientBillingRecipientDto recipient) {}
