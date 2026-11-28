package com.psymate.billing.controller;

import com.psymate.billing.dto.BillingSummaryDto;
import com.psymate.billing.dto.PatientBillingDto;
import com.psymate.billing.service.BillingSummaryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.UUID;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Chiffres de la facturation (M15-10, L5.4) : bandeau du module et carte de la fiche patient. La
 * route {@code /api/patients/{id}/billing} est servie par billing (comme {@code billing-profile}),
 * pas par le module des patients.
 */
@Tag(
    name = "Facturation : chiffres",
    description =
        "Chiffres calculés par l'API au jour de Europe/Paris : encaissé du mois, restes dus,"
            + " retards, séances à facturer. Montants en centimes d'euro entiers.")
@RestController
class BillingSummaryController {

  private static final String PROBLEM = "application/problem+json";

  private final BillingSummaryService summaries;

  BillingSummaryController(BillingSummaryService summaries) {
    this.summaries = summaries;
  }

  @GetMapping("/api/billing/summary")
  @Operation(
      summary = "Chiffres du bandeau de la facturation",
      description =
          """
          Session praticien. Mois courant au jour de Europe/Paris : encaissé (paiements non \
          annulés reçus ce mois, remboursements déduits) et nombre de paiements ; restes dus et \
          nombre de factures émises concernées ; retards (échéance passée, reste dû positif) et \
          jours de retard de la plus ancienne ; séances à facturer, somme de leurs tarifs (G Q87) \
          et nombre de séances sans tarif.\
          """)
  @ApiResponses({@ApiResponse(responseCode = "200", description = "Les chiffres.")})
  BillingSummaryDto billingSummary() {
    return summaries.summary();
  }

  @GetMapping("/api/patients/{id}/billing")
  @Operation(
      summary = "Facturation d'un patient",
      description =
          """
          Session praticien. Pour la fiche d'un patient (archivé compris) : somme des restes dus \
          de ses factures émises et leur nombre, échéance la plus proche d'une facture avec un \
          reste dû, nombre de séances à facturer, tarif commun (son tarif, sinon le prix de la \
          prestation par défaut) et son origine, destinataire par défaut d'une nouvelle facture.\
          """)
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "La facturation du patient."),
    @ApiResponse(
        responseCode = "400",
        description = "MALFORMED_REQUEST : identifiant qui n'est pas un UUID.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "404",
        description = "PATIENT_NOT_FOUND : patient inexistant ou d'un autre praticien.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  PatientBillingDto patientBilling(
      @Parameter(
              description = "Identifiant du patient.",
              example = "3f8e2b1a-6c4d-4e57-9a0b-1d2c3e4f5a6b")
          @PathVariable
          UUID id) {
    return summaries.patientBilling(id);
  }
}
