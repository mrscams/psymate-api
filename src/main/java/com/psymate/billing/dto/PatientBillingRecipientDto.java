package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** Destinataire par défaut d'une nouvelle facture du patient (L5.4 {@code recipient}). */
@Schema(
    description =
        "Destinataire qu'aurait une nouvelle facture : le tiers payeur du profil de facturation"
            + " s'il est renseigné, sinon le patient avec l'adresse de son profil.")
public record PatientBillingRecipientDto(
    @Schema(description = "Nom du destinataire.", example = "Hélène Roux") String name,
    @Schema(description = "Adresse, lignes séparées par des sauts de ligne. Null sans adresse.")
        String addressLines) {}
