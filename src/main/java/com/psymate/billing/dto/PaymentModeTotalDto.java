package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/** Somme nette d'un mode de paiement sur la période (L5.4 {@code totals.byMode}). */
@Schema(description = "Somme nette d'un mode sur la période, remboursements déduits.")
public record PaymentModeTotalDto(
    @Schema(description = "Mode : cash, cheque, transfer, card ou other.", example = "cheque")
        String mode,
    @Schema(description = "Montant net en centimes.", format = "int64", example = "18000")
        long amount) {}
