package com.psymate.billing.service;

import com.psymate.billing.dto.BillingSummaryDto;
import com.psymate.billing.dto.PatientBillingDto;
import com.psymate.billing.dto.PaymentAssembler;
import com.psymate.billing.model.BillingNumbering;
import com.psymate.billing.model.InvoiceRecipients;
import com.psymate.billing.repository.BillingPatientRepository;
import com.psymate.billing.repository.InvoiceRepository;
import com.psymate.billing.repository.PaymentRepository;
import com.psymate.identity.api.CurrentPractitioner;
import com.psymate.patients.api.PatientAccessException;
import com.psymate.patients.api.PatientBillingView;
import com.psymate.patients.api.PatientFacade;
import com.psymate.shared.problem.ProblemException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Chiffres de la facturation (M15-10, L5.4) : le bandeau ({@code GET /api/billing/summary}) et la
 * carte de la fiche patient ({@code GET /api/patients/{id}/billing}). Tout est calculé côté API, au
 * jour de Europe/Paris selon l'horloge injectée : encaissé du mois et restes dus en SQL ({@code
 * PaymentNativeQueries}, {@code InvoiceNativeQueries}), séances à facturer chiffrées selon G Q87
 * ({@link BillableSessionService}). Le client n'additionne rien.
 */
@Service
public class BillingSummaryService {

  private final PaymentRepository payments;
  private final InvoiceRepository invoices;
  private final BillingPatientRepository profiles;
  private final BillableSessionService billable;
  private final PatientFacade patients;
  private final PaymentAssembler assembler;
  private final Clock clock;

  public BillingSummaryService(
      PaymentRepository payments,
      InvoiceRepository invoices,
      BillingPatientRepository profiles,
      BillableSessionService billable,
      PatientFacade patients,
      PaymentAssembler assembler,
      Clock clock) {
    this.payments = payments;
    this.invoices = invoices;
    this.profiles = profiles;
    this.billable = billable;
    this.patients = patients;
    this.assembler = assembler;
    this.clock = clock;
  }

  // ---- règle pure (testée unitairement)

  /**
   * Aujourd'hui au jour de Europe/Paris selon l'horloge : 23 h 59 à Paris est encore la veille de
   * minuit, quelle que soit l'heure UTC. Le retard (G Q88 : échéance avant aujourd'hui) bascule
   * donc le lendemain de l'échéance, à minuit heure de Paris.
   */
  static LocalDate parisToday(Clock clock) {
    return LocalDate.now(clock.withZone(BillingNumbering.ZONE));
  }

  // ---- lecture

  /**
   * Bandeau : encaissé du mois courant (paiements non annulés reçus ce mois, remboursements
   * déduits) et nombre de paiements ; restes dus et retards des factures émises ; séances à
   * facturer.
   */
  @Transactional(readOnly = true)
  public BillingSummaryDto summary() {
    CurrentPractitioner me = me();
    LocalDate today = parisToday(clock);
    YearMonth month = YearMonth.from(today);
    return assembler.toSummary(
        month.toString(),
        payments.totals(me.id(), month.atDay(1), month.atEndOfMonth(), null),
        invoices.outstanding(me.id(), null, today),
        billable.figures(me, null));
  }

  /**
   * Facturation d'un patient du praticien (404 PATIENT_NOT_FOUND sinon, archivé compris) : restes
   * dus de ses factures émises, échéance la plus proche, séances à facturer, tarif commun (G Q87)
   * et destinataire par défaut d'une nouvelle facture.
   */
  @Transactional(readOnly = true)
  public PatientBillingDto patientBilling(UUID patientId) {
    CurrentPractitioner me = me();
    PatientBillingView patient =
        patients
            .billingIdentity(patientId)
            .filter(v -> me.id().equals(v.ownerId()))
            .orElseThrow(PatientAccessException::notFound);
    return assembler.toPatientBilling(
        patient,
        invoices.outstanding(me.id(), patientId, parisToday(clock)),
        billable.figures(me, patientId),
        billable.patientRate(patientId, me),
        InvoiceRecipients.defaultFor(
            patient, profiles.findByPatientIdAndPractitionerId(patientId, me.id()).orElse(null)));
  }

  private static CurrentPractitioner me() {
    return CurrentPractitioner.get()
        .orElseThrow(() -> new ProblemException(401, "UNAUTHENTICATED", "Session requise."));
  }
}
