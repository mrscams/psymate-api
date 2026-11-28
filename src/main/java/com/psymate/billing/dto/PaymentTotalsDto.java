package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** Totaux du journal sur toute la période (L5.4 {@code totals}). */
@Schema(
    description =
        "Totaux de toute la période (pas de la page) : paiements annulés exclus, remboursements"
            + " déduits ; le filtre de mode s'applique.")
public record PaymentTotalsDto(
    @Schema(
            description = "Montant net en centimes : paiements moins remboursements.",
            format = "int64",
            example = "108000")
        long amount,
    @Schema(description = "Nombre de paiements.", example = "18") int paymentCount,
    @Schema(description = "Nombre de remboursements.", example = "1") int refundCount,
    @Schema(
            description =
                "Montant net par mode, modes présents sur la période seulement, dans l'ordre"
                    + " transfer, cheque, cash, card, other.")
        List<PaymentModeTotalDto> byMode) {}
