package com.psymate.billing.controller;

import com.psymate.billing.dto.BillingPaymentDto;
import com.psymate.billing.dto.PaymentPageDto;
import com.psymate.billing.dto.RecordPaymentRequest;
import com.psymate.billing.service.InvoicePdfService;
import com.psymate.billing.service.PaymentJournalService;
import com.psymate.billing.service.PaymentReceiptService;
import com.psymate.billing.service.PaymentService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Content;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.time.LocalDate;
import java.util.UUID;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/**
 * Paiements, journal des encaissements, reçu et export (M15-10, L5.4 ; G Q90, Q95). Montants en
 * centimes d'euro entiers (G Q84). Un paiement ne se supprime jamais et son montant ne change
 * jamais : il s'annule. Reçu et export restent en français quelle que soit la langue servie.
 */
@Tag(
    name = "Facturation : paiements",
    description =
        "Paiements reçus et remboursements, journal des encaissements, reçu et export. Montants"
            + " en centimes d'euro entiers (6000 = 60,00 €). Un paiement ne se supprime pas : il"
            + " s'annule.")
@RestController
class PaymentController {

  private static final String PROBLEM = "application/problem+json";
  private static final String PDF = "application/pdf";
  private static final String CSV = "text/csv";
  private static final String ID_EXAMPLE = "3f8e2b1a-6c4d-4e57-9a0b-1d2c3e4f5a6b";
  private static final String MALFORMED =
      "MALFORMED_REQUEST : identifiant qui n'est pas un UUID, ou corps JSON illisible.";
  private static final String PAYMENT_NOT_FOUND =
      "PAYMENT_NOT_FOUND : paiement inexistant ou d'un autre praticien.";

  private final PaymentService payments;
  private final PaymentJournalService journal;
  private final PaymentReceiptService receipts;

  PaymentController(
      PaymentService payments, PaymentJournalService journal, PaymentReceiptService receipts) {
    this.payments = payments;
    this.journal = journal;
    this.receipts = receipts;
  }

  @PostMapping("/api/invoices/{id}/payments")
  @ResponseStatus(HttpStatus.CREATED)
  @Operation(
      summary = "Enregistre un paiement",
      description =
          """
          Session praticien. Facture émise : paiement reçu (kind payment), au plus le reste dû ; \
          le statut devient partial ou paid. Avoir dont le remboursement dû est positif : \
          remboursement versé (kind refund), au plus le remboursement encore dû. Le reste dû \
          (paid) est tenu dans la même transaction, sous verrou de la facture ; historique \
          payment_recorded (identifiant et mode, sans montant). Répond le paiement créé.\
          """)
  @ApiResponses({
    @ApiResponse(responseCode = "201", description = "Paiement enregistré."),
    @ApiResponse(
        responseCode = "400",
        description = MALFORMED,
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
            "INVOICE_NOT_PAYABLE : brouillon, facture annulée, ou avoir sans remboursement dû."
                + " AMOUNT_EXCEEDS_BALANCE : montant au-delà du reste dû (balanceDue dans le"
                + " problème, en centimes) ou, pour un avoir, du remboursement encore dû"
                + " (refundDue).",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "422",
        description =
            "VALIDATION_FAILED avec errors[] : amount REQUIRED, OUT_OF_RANGE (pas strictement"
                + " positif, ou au-delà d'un entier 32 bits) ou INVALID_FORMAT (décimal, chaîne) ;"
                + " mode REQUIRED, INVALID_VALUE ou MODE_NOT_ACCEPTED (paiement dont le mode est"
                + " absent des modes acceptés ; other toujours accepté) ; receivedOn REQUIRED,"
                + " INVALID_FORMAT ou OUT_OF_RANGE (date future) ; reference OUT_OF_RANGE (120"
                + " caractères) ; note OUT_OF_RANGE (500 caractères) ; UNKNOWN_FIELD.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  BillingPaymentDto recordPayment(
      @Parameter(description = "Identifiant de la facture ou de l'avoir.", example = ID_EXAMPLE)
          @PathVariable
          UUID id,
      @Valid @RequestBody RecordPaymentRequest request) {
    return payments.record(id, request);
  }

  @PostMapping("/api/payments/{id}/cancel")
  @Operation(
      summary = "Annule un paiement",
      description =
          """
          Session praticien. Pose cancelledAt ; la ligne reste (aucun paiement n'est supprimé) ; \
          le reste dû de la facture (ou le remboursement dû de l'avoir) revient ; historique \
          payment_cancelled. Idempotent : un paiement déjà annulé est répondu tel quel. Un \
          paiement (kind payment) d'une facture qui porte un avoir émis ne s'annule plus ; un \
          remboursement s'annule toujours. Répond le paiement annulé.\
          """)
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Paiement annulé."),
    @ApiResponse(
        responseCode = "400",
        description = MALFORMED,
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "404",
        description = PAYMENT_NOT_FOUND,
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "409",
        description =
            "PAYMENT_NOT_CANCELLABLE : paiement d'une facture qui porte un avoir émis (le"
                + " remboursement dû de l'avoir en tient compte) ; rien ne change.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  BillingPaymentDto cancelPayment(
      @Parameter(description = "Identifiant du paiement.", example = ID_EXAMPLE) @PathVariable
          UUID id) {
    return payments.cancel(id);
  }

  @GetMapping("/api/payments")
  @Operation(
      summary = "Journal des encaissements",
      description =
          """
          Session praticien. Paiements et remboursements reçus de from à to inclus (date de \
          réception ; chaque borne facultative), d'un seul mode si mode est donné, annulés \
          compris (cancelledAt) : date de réception décroissante, puis identifiant décroissant ; \
          pagination par curseur. totals porte sur toute la période et le mode demandés, pas sur \
          la page : paiements annulés exclus, remboursements déduits.\
          """)
  @ApiResponses({
    @ApiResponse(responseCode = "200", description = "Une page du journal et ses totaux."),
    @ApiResponse(
        responseCode = "422",
        description =
            "VALIDATION_FAILED avec errors[] : from, to INVALID_FORMAT ; to OUT_OF_RANGE (avant"
                + " from) ; mode INVALID_VALUE ; limit OUT_OF_RANGE (1 à 100) ou INVALID_FORMAT ;"
                + " cursor INVALID_FORMAT.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  PaymentPageDto listPayments(
      @Parameter(description = "Première date de réception incluse (AAAA-MM-JJ).")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
          LocalDate from,
      @Parameter(description = "Dernière date de réception incluse (AAAA-MM-JJ).")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
          LocalDate to,
      @Parameter(
              description = "Un seul mode : transfer, cheque, cash, card ou other.",
              schema =
                  @Schema(
                      type = "string",
                      allowableValues = {"transfer", "cheque", "cash", "card", "other"}))
          @RequestParam(required = false)
          String mode,
      @Parameter(description = "Curseur opaque (nextCursor de la page précédente).")
          @RequestParam(required = false)
          String cursor,
      @Parameter(
              description = "Taille de la page, de 1 à 100 ; 50 par défaut.",
              schema = @Schema(type = "integer", format = "int32", minimum = "1", maximum = "100"))
          @RequestParam(required = false)
          Integer limit) {
    return journal.list(from, to, mode, cursor, limit);
  }

  @GetMapping("/api/payments/{id}/receipt")
  @Operation(
      summary = "Télécharge le reçu d'un paiement",
      description =
          """
          Session praticien. application/pdf, A4, en français, rendu à la demande (jamais \
          rangé) : émetteur de la facture, destinataire, date, mode, référence, montant, total \
          de la facture et reste à régler à ce jour ; pour un remboursement, le numéro de \
          l'avoir. Un paiement annulé garde son reçu, marqué « Annulé ». La note n'y figure pas. \
          Fichier recu-{numéro}-{date}.pdf.\
          """)
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Le PDF, en pièce jointe (Content-Disposition).",
        content = @Content(mediaType = PDF, schema = @Schema(type = "string", format = "binary"))),
    @ApiResponse(
        responseCode = "400",
        description = MALFORMED,
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "404",
        description = PAYMENT_NOT_FOUND,
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "500",
        description = "PDF_UNAVAILABLE : le PDF n'a pas pu être produit.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  ResponseEntity<byte[]> paymentReceipt(
      @Parameter(description = "Identifiant du paiement.", example = ID_EXAMPLE) @PathVariable
          UUID id) {
    InvoicePdfService.PdfFile file = receipts.receipt(id);
    return download(file.filename(), MediaType.APPLICATION_PDF, file.content());
  }

  @GetMapping("/api/payments/export")
  @Operation(
      summary = "Exporte le journal des encaissements",
      description =
          """
          Session praticien. Téléchargement direct (Content-Disposition), en français, des \
          paiements et remboursements non annulés reçus de from à to inclus (un an au plus), du \
          plus ancien au plus récent. Colonnes : date (JJ/MM/AAAA), numéro de la facture ou de \
          l'avoir, mode, référence, montant ; le nom complet du patient (après le numéro) \
          seulement avec identity=full_name : par défaut, aucun nom. CSV : UTF-8 avec marque \
          d'ordre des octets, séparateur point-virgule, fins de ligne CRLF, montants en euros à \
          virgule (60,00 ; négatifs pour un remboursement). PDF : A4, mêmes colonnes, totaux de \
          la période par mode. Fichier encaissements-{from}-{to}.csv ou .pdf.\
          """)
  @ApiResponses({
    @ApiResponse(
        responseCode = "200",
        description = "Le fichier, en pièce jointe (Content-Disposition).",
        content = {
          @Content(mediaType = CSV, schema = @Schema(type = "string", format = "binary")),
          @Content(mediaType = PDF, schema = @Schema(type = "string", format = "binary"))
        }),
    @ApiResponse(
        responseCode = "422",
        description =
            "VALIDATION_FAILED avec errors[] : from, to REQUIRED ou INVALID_FORMAT ; to"
                + " OUT_OF_RANGE (avant from, ou un an ou plus après from) ; format INVALID_VALUE"
                + " (csv ou pdf) ; identity INVALID_VALUE (document_number ou full_name).",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class))),
    @ApiResponse(
        responseCode = "500",
        description = "PDF_UNAVAILABLE : le PDF n'a pas pu être produit.",
        content =
            @Content(mediaType = PROBLEM, schema = @Schema(implementation = ProblemDetail.class)))
  })
  ResponseEntity<byte[]> exportPayments(
      @Parameter(description = "Première date de réception incluse (AAAA-MM-JJ). Obligatoire.")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
          LocalDate from,
      @Parameter(
              description =
                  "Dernière date de réception incluse (AAAA-MM-JJ), moins d'un an après from."
                      + " Obligatoire.")
          @RequestParam(required = false)
          @DateTimeFormat(iso = DateTimeFormat.ISO.DATE)
          LocalDate to,
      @Parameter(
              description = "csv (par défaut) ou pdf.",
              schema =
                  @Schema(
                      type = "string",
                      allowableValues = {"csv", "pdf"}))
          @RequestParam(required = false)
          String format,
      @Parameter(
              description =
                  "document_number (par défaut) : aucun nom ; full_name : nom complet du patient.",
              schema =
                  @Schema(
                      type = "string",
                      allowableValues = {"document_number", "full_name"}))
          @RequestParam(required = false)
          String identity) {
    PaymentJournalService.ExportFile file = journal.export(from, to, format, identity);
    return download(file.filename(), MediaType.parseMediaType(file.contentType()), file.content());
  }

  private static ResponseEntity<byte[]> download(String filename, MediaType type, byte[] content) {
    return ResponseEntity.ok()
        .header(
            HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(filename).build().toString())
        .header(HttpHeaders.CACHE_CONTROL, "no-store")
        .contentType(type)
        .body(content);
  }
}
