package com.psymate.billing.controller;

import com.psymate.billing.dto.SendInvoiceRequest;
import com.psymate.billing.service.InvoiceSendService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.headers.Header;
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
 * Envoi d'une facture ou d'un avoir par e-mail (M15-11, L5.3 {@code send} ; G Q94). Jamais
 * automatique : le praticien valide le destinataire, l'objet et le message.
 */
@Tag(
    name = "Facturation : factures",
    description =
        "Brouillons de facture, liste et lecture des factures. Montants en centimes d'euro"
            + " entiers (6000 = 60,00 €). Une ligne de séance ne porte aucun texte clinique : une"
            + " date et une désignation.")
@RestController
class InvoiceSendController {

  private static final String PROBLEM = "application/problem+json";
  private static final String ID_EXAMPLE = "3f8e2b1a-6c4d-4e57-9a0b-1d2c3e4f5a6b";

  private final InvoiceSendService sending;

  InvoiceSendController(InvoiceSendService sending) {
    this.sending = sending;
  }

  @PostMapping("/api/invoices/{id}/send")
  @ResponseStatus(HttpStatus.ACCEPTED)
  @Operation(
      summary = "Envoie une facture ou un avoir par e-mail",
      description =
          """
          Session praticien. Envoi immédiat (synchrone) par le serveur d'envoi de \
          l'application : expéditeur technique de PsyMate, nom affiché « {praticien} via \
          PsyMate », Reply-To = e-mail affiché des réglages (sinon celui du compte ; aucun \
          Reply-To s'il n'y en a pas), objet et message tels que validés par le praticien, en \
          texte brut, variables {numéro}, {montant}, {reste dû}, {échéance} remplacées \
          (montants en euros à virgule, échéance JJ/MM/AAAA ; pour un avoir, montant négatif et \
          reste dû 0), le PDF rangé à l'émission en pièce jointe ({numéro}.pdf), et rien \
          d'autre. Une facture émise ou annulée et un avoir s'envoient ; un brouillon non. 30 \
          envois par heure et par praticien au plus (chaque tentative compte). L'envoi réussi \
          est inscrit dans l'historique (sent, avec l'adresse et le modèle). 202 sans corps.\
          """)
  @ApiResponses({
    @ApiResponse(responseCode = "202", description = "E-mail remis au serveur d'envoi."),
    @ApiResponse(
        responseCode = "400",
        description =
            "MALFORMED_REQUEST : identifiant qui n'est pas un UUID, ou corps JSON illisible.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "404",
        description = "INVOICE_NOT_FOUND : document inexistant ou d'un autre praticien.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "409",
        description = "INVOICE_NOT_ISSUED : un brouillon ne s'envoie pas.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "422",
        description =
            "VALIDATION_FAILED avec errors[] : to EMAIL_INVALID (absente, mal formée, plusieurs"
                + " adresses, plus de 320 caractères) ; subject REQUIRED, OUT_OF_RANGE (200) ou"
                + " INVALID_VALUE (saut de ligne) ; body REQUIRED ou OUT_OF_RANGE (5000) ;"
                + " template REQUIRED ou INVALID_VALUE ; UNKNOWN_FIELD.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "403",
        description =
            "ACCOUNT_NOT_APPROVED : le dossier professionnel du compte n'est pas validé ; rien"
                + " n'est envoyé (le PDF reste téléchargeable).",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "429",
        description =
            "TOO_MANY_EMAILS : 30 envois dans l'heure ; en-tête Retry-After et retryAfterSeconds"
                + " (secondes). Rien n'est envoyé.",
        headers =
            @Header(
                name = "Retry-After",
                description = "Secondes avant de pouvoir envoyer de nouveau.",
                schema = @Schema(type = "integer")),
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "500",
        description =
            "PDF_UNAVAILABLE : le PDF rangé du document est illisible ; rien n'est envoyé.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "503",
        description =
            "EMAIL_NOT_SENT : le serveur d'envoi a refusé le message ou ne répond pas ; rien"
                + " n'est inscrit dans l'historique.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  void sendInvoice(
      @Parameter(description = "Identifiant de la facture ou de l'avoir.", example = ID_EXAMPLE)
          @PathVariable
          UUID id,
      @Valid @RequestBody SendInvoiceRequest request) {
    sending.send(id, request);
  }
}
