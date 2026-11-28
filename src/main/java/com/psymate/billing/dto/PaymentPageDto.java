package com.psymate.billing.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/** Une page du journal des paiements (L5.4), son curseur et les totaux de la période. */
@Schema(
    description =
        "Une page du journal : date de réception décroissante, puis identifiant décroissant ;"
            + " totaux de toute la période.")
public record PaymentPageDto(
    @Schema(description = "Paiements et remboursements de la page, annulés compris.")
        List<PaymentJournalItemDto> items,
    @Schema(
            description =
                "Curseur opaque de la page suivante (paramètre cursor). Null sur la dernière"
                    + " page.")
        String nextCursor,
    @Schema(description = "Totaux de toute la période.") PaymentTotalsDto totals) {}
