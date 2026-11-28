package com.psymate.billing.controller;

import com.psymate.billing.dto.CreateCreditNoteRequest;
import com.psymate.billing.dto.InvoiceDto;
import com.psymate.billing.service.CreditNoteService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Avoirs (M15-11, L5.3 {@code credit-notes} ; G Q89, Q91, Q93). Un avoir est émis d'emblée sur une
 * facture émise : numéro de la suite des avoirs, PDF rangé, facture d'origine créditée (et annulée
 * si plus aucune ligne ne reste), séances des lignes annulées de nouveau à facturer. Le
 * remboursement d'un avoir passe par {@code POST /api/invoices/{id}/payments} (M15-10).
 */
@Tag(
    name = "Facturation : factures",
    description =
        "Brouillons de facture, liste et lecture des factures. Montants en centimes d'euro"
            + " entiers (6000 = 60,00 €). Une ligne de séance ne porte aucun texte clinique : une"
            + " date et une désignation.")
@RestController
class CreditNoteController {

  private static final String PROBLEM = "application/problem+json";
  private static final String ID_EXAMPLE = "3f8e2b1a-6c4d-4e57-9a0b-1d2c3e4f5a6b";

  private final CreditNoteService creditNotes;

  CreditNoteController(CreditNoteService creditNotes) {
    this.creditNotes = creditNotes;
  }

  @PostMapping("/api/invoices/{id}/credit-notes")
  @ResponseStatus(HttpStatus.CREATED)
  @Operation(
      summary = "Émet un avoir sur une facture",
      description =
          """
          Session praticien. Avoir émis d'emblée (pas de brouillon d'avoir), en une \
          transaction : numéro attribué dans la suite des avoirs du praticien et de l'année du \
          jour (Europe/Paris), à condition que expectedNumber soit encore le suivant ; date \
          d'émission aujourd'hui ; destinataire de la facture ; émetteur du moment avec la TVA \
          de la facture ; une ligne par ligne annulée (même désignation, date, quantité ; prix \
          unitaire et montant opposés, donc négatifs pour une séance) ; total négatif ; \
          refundDue = ce que l'avoir dépasse du reste dû de la facture (à rembourser par \
          POST /api/invoices/{avoir}/payments). Portée full : toutes les lignes encore non \
          créditées ; lines : les lignes de lineIds, entières. Sur la facture d'origine, seuls \
          credited, le statut (void quand plus aucune ligne ne reste) et updatedAt changent ; \
          historique credit_note_issued (et voided) ; les séances des lignes annulées \
          reviennent à facturer. Le PDF est rendu une fois, maintenant, et rangé chiffré. Un \
          paiement de la facture ne s'annule plus ensuite (409 PAYMENT_NOT_CANCELLABLE). \
          Répond l'avoir (forme Invoice, kind credit_note, status issued).\
          """)
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Avoir émis."),
    @ApiResponse(
        responseCode = "400",
        description =
            "MALFORMED_REQUEST : identifiant qui n'est pas un UUID, ou corps JSON illisible.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "404",
        description = "INVOICE_NOT_FOUND : facture inexistante ou d'un autre praticien.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "409",
        description =
            "INVOICE_NOT_ISSUED : la facture est un brouillon. CREDIT_NOTE_NOT_CREDITABLE : le"
                + " document est un avoir. INVOICE_VOID : la facture est déjà annulée par un"
                + " avoir. LINE_ALREADY_CREDITED : une ligne demandée est déjà annulée (lineId"
                + " dans le problème). CREDIT_NOTE_NUMBER_CHANGED : expectedNumber n'est plus le"
                + " suivant (nextNumber dans le problème) ; rien n'est émis.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "422",
        description =
            "VALIDATION_FAILED avec errors[] : scope REQUIRED ou INVALID_VALUE ; lineIds"
                + " REQUIRED (portée lines sans lineIds), OUT_OF_RANGE (vide, ou plus de 300),"
                + " INVALID_VALUE (portée full avec des lignes, ou avoir partiel dont le"
                + " sous-total n'est pas positif ou qui dépasserait le total de la facture) ;"
                + " lineIds[i] INVALID_VALUE (doublon, ou ligne d'une autre facture), REQUIRED ou"
                + " INVALID_FORMAT ; reasonCode REQUIRED ou INVALID_VALUE ; reasonText"
                + " REASON_TEXT_REQUIRED (motif other sans texte) ou OUT_OF_RANGE (300) ;"
                + " expectedNumber REQUIRED ou OUT_OF_RANGE (30) ; UNKNOWN_FIELD.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "500",
        description =
            "PDF_UNAVAILABLE : le PDF de l'avoir n'a pas pu être produit ; rien n'est émis.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  InvoiceDto createCreditNote(
      @Parameter(description = "Identifiant de la facture à annuler.", example = ID_EXAMPLE)
          @PathVariable
          UUID id,
      @Valid @RequestBody CreateCreditNoteRequest request) {
    return creditNotes.create(id, request);
  }
}
