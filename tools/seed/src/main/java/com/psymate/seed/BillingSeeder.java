package com.psymate.seed;

import com.psymate.seed.ApiClient.Response;
import com.psymate.seed.BillingScenario.BillingPlan;
import com.psymate.seed.BillingScenario.Credit;
import com.psymate.seed.BillingScenario.InvoicePlan;
import com.psymate.seed.BillingScenario.Line;
import com.psymate.seed.BillingScenario.PatientSessions;
import com.psymate.seed.BillingScenario.Payment;
import com.psymate.seed.BillingScenario.Profile;
import com.psymate.seed.BillingScenario.Role;
import com.psymate.seed.BillingScenario.Service;
import com.psymate.seed.BillingScenario.Session;
import com.psymate.seed.Plan.Practitioner;
import com.psymate.seed.StepExecutor.Transport;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Écrit la facturation de démonstration d'un praticien (M15-12) par l'API REST seulement, à partir
 * de {@link BillingScenario} :
 *
 * <ol>
 *   <li>réglages ({@code PUT /api/me/billing-settings}) s'ils diffèrent de ceux du plan ;
 *   <li>prestations manquantes, par libellé ({@code POST /api/me/billing-services}) ;
 *   <li>profils de facturation qui diffèrent ({@code PUT /api/patients/{id}/billing-profile}) ;
 *   <li>si le praticien n'a encore aucune facture : séances (chronologie {@code types=session},
 *       puis {@code GET /api/entries/{id}} des plus récentes pour garder les séances closes de kind
 *       {@code session}), écart des anciennes ({@code POST …/dismiss}), séances laissées à facturer
 *       créées tout de suite ({@code POST …/restore}, sans attendre l'écoute asynchrone de {@code
 *       SessionClosed}), puis les factures dans l'ordre d'émission : brouillon ({@code POST
 *       /api/invoices}), date d'émission et échéance ({@code PATCH}), émission ({@code POST
 *       …/issue}, avec {@code alreadyPaid} pour un règlement à la séance), paiements ({@code POST
 *       …/payments}), enfin les deux avoirs ({@code POST …/credit-notes}).
 * </ol>
 *
 * <p>Idempotence : réglages, prestations et profils sont relus et seuls les écarts sont écrits ;
 * les factures ne sont écrites que si {@code GET /api/invoices} est vide (« déjà présentes »
 * sinon), comme l'agenda. Une écriture interrompue au milieu des factures laisse un jeu partiel que
 * la relance ne complète pas : le contrôle final le signale, {@code make db-reset} puis {@code make
 * seed} repart de zéro.
 */
public final class BillingSeeder {

  /** Au-delà, les écarts de séances sont répartis sur plusieurs sessions (600 requêtes/min). */
  static final int DISMISS_PER_SESSION = 150;

  /** Bilan pour un praticien. */
  public record Result(
      Practitioner who,
      boolean settingsWritten,
      int servicesCreated,
      int profilesWritten,
      String skipped,
      int dismissed,
      int notBillable,
      int keptPending,
      Map<Role, List<String>> numbers,
      int drafts,
      int payments,
      List<String> creditNotes) {

    /** Faux si les factures n'ont pas été écrites ({@link #skipped} dit pourquoi). */
    public boolean invoicesWritten() {
      return skipped == null;
    }

    public String describe() {
      StringBuilder sb =
          new StringBuilder("Facturation de ")
              .append(Accounts.of(who).firstName())
              .append(" : réglages ")
              .append(settingsWritten ? "enregistrés" : "déjà en place")
              .append(", ")
              .append(servicesCreated)
              .append(" prestation(s) créée(s), ")
              .append(profilesWritten)
              .append(" profil(s) de facturation écrit(s) ; ");
      if (!invoicesWritten()) {
        return sb.append(skipped).append(", rien d'écrit").toString();
      }
      int issued = numbers.values().stream().mapToInt(List::size).sum();
      sb.append(dismissed)
          .append(" séance(s) écartée(s)")
          .append(notBillable > 0 ? " (" + notBillable + " non facturable(s) ignorée(s))" : "")
          .append(", ")
          .append(keptPending)
          .append(" laissée(s) à facturer ; ")
          .append(issued)
          .append(" factures émises (");
      List<String> parts = new ArrayList<>();
      numbers.forEach(
          (role, list) ->
              parts.add(role.name().toLowerCase(Locale.ROOT) + " " + String.join(", ", list)));
      sb.append(String.join(" ; ", parts))
          .append("), ")
          .append(drafts)
          .append(" brouillons, ")
          .append(payments)
          .append(" paiements, avoirs ")
          .append(String.join(", ", creditNotes));
      return sb.toString();
    }
  }

  private BillingSeeder() {}

  /**
   * @param api session principale du praticien
   * @param extraSession ouvre une nouvelle session du même praticien (écarts en parallèle)
   * @param workers sessions au plus pour les écarts
   * @param today jour courant à Paris
   */
  public static Result seed(
      Practitioner who,
      Transport api,
      Supplier<Transport> extraSession,
      int workers,
      LocalDate today) {
    List<String> patients = AgendaSeeder.seedPatients(api);

    boolean settingsWritten = false;
    Map<String, Object> wanted = BillingScenario.settings(who);
    Map<String, Object> current = expect(api, "GET", "/api/me/billing-settings", null, 200).json();
    if (!settingsMatch(current, wanted)) {
      expect(api, "PUT", "/api/me/billing-settings", wanted, 200);
      settingsWritten = true;
    }

    Map<String, String> serviceIds = new HashMap<>();
    Map<String, String> byLabel = existingServices(api);
    int servicesCreated = 0;
    List<Service> services = BillingScenario.services(who);
    for (int i = 0; i < services.size(); i++) {
      Service s = services.get(i);
      String id = byLabel.get(s.label());
      if (id == null) {
        id = idOf(expect(api, "POST", "/api/me/billing-services", s.body(i == 0), 201));
        servicesCreated++;
      }
      serviceIds.put(s.key(), id);
    }

    int profilesWritten = 0;
    for (Map.Entry<String, Profile> e : BillingScenario.profiles(who, patients).entrySet()) {
      String path = "/api/patients/" + e.getKey() + "/billing-profile";
      Map<String, Object> profile = expect(api, "GET", path, null, 200).json();
      if (!profileMatches(profile, e.getValue())) {
        expect(api, "PUT", path, e.getValue().body(), 200);
        profilesWritten++;
      }
    }

    Map<String, Object> firstPage = expect(api, "GET", "/api/invoices?limit=100", null, 200).json();
    int existing = firstPage.get("items") instanceof List<?> l ? l.size() : 0;
    if (existing > 0 || patients.isEmpty()) {
      return new Result(
          who,
          settingsWritten,
          servicesCreated,
          profilesWritten,
          patients.isEmpty()
              ? "aucun patient du seed"
              : "factures déjà présentes ("
                  + existing
                  + (firstPage.get("nextCursor") != null ? " et plus" : "")
                  + ")",
          0,
          0,
          0,
          Map.of(),
          0,
          0,
          List.of());
    }

    List<PatientSessions> sessions = readSessions(api, patients);
    BillingPlan plan;
    try {
      plan = BillingScenario.plan(who, sessions, today);
    } catch (IllegalStateException e) {
      throw new SeedException(e.getMessage(), e);
    }
    List<String> problems = BillingScenario.problems(plan, today);
    if (!problems.isEmpty()) {
      throw new SeedException("Plan de facturation invalide : " + String.join(" ; ", problems));
    }

    int[] dismissal = dismiss(api, extraSession, workers, plan.dismiss());
    int kept = 0;
    for (String id : plan.keepPending()) {
      Response r = api.call("POST", "/api/billing/billable-sessions/" + id + "/restore", null);
      if (r.status() == 204) {
        kept++;
      } else if (r.status() != 404) {
        throw new ApiClient.ApiException(
            "POST", "/api/billing/billable-sessions/" + id + "/restore", r);
      }
    }

    Map<Role, List<String>> numbers = new LinkedHashMap<>();
    Map<InvoicePlan, Map<String, Object>> issued = new LinkedHashMap<>();
    int payments = 0;
    int drafts = 0;
    for (InvoicePlan invoice : plan.invoices()) {
      Map<String, Object> created =
          expect(api, "POST", "/api/invoices", createBody(invoice, serviceIds), 201).json();
      String id = String.valueOf(created.get("id"));
      if (!invoice.issued()) {
        drafts++;
        continue;
      }
      Map<String, Object> patch = new LinkedHashMap<>();
      patch.put("issueDate", invoice.issueDate().toString());
      if (invoice.dueTerm() != null) {
        patch.put("dueTerm", invoice.dueTerm());
        patch.put("dueOn", invoice.dueOn().toString());
      }
      Map<String, Object> draft = expect(api, "PATCH", "/api/invoices/" + id, patch, 200).json();
      Map<String, Object> issue = new LinkedHashMap<>();
      issue.put("expectedNumber", draft.get("nextNumberPreview"));
      Payment payment = invoice.payment();
      if (payment != null && payment.atIssue()) {
        Map<String, Object> paid = new LinkedHashMap<>();
        paid.put("mode", payment.mode());
        paid.put("receivedOn", payment.receivedOn().toString());
        issue.put("alreadyPaid", paid);
        payments++;
      }
      Map<String, Object> done =
          expect(api, "POST", "/api/invoices/" + id + "/issue", issue, 200).json();
      numbers
          .computeIfAbsent(invoice.role(), k -> new ArrayList<>())
          .add(String.valueOf(done.get("number")));
      if (payment != null && !payment.atIssue()) {
        long amount =
            payment.amount() != null
                ? payment.amount()
                : ((Number) done.get("balanceDue")).longValue();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("amount", amount);
        body.put("mode", payment.mode());
        body.put("receivedOn", payment.receivedOn().toString());
        if (payment.reference() != null) {
          body.put("reference", payment.reference());
        }
        if (payment.note() != null) {
          body.put("note", payment.note());
        }
        expect(api, "POST", "/api/invoices/" + id + "/payments", body, 201);
        payments++;
      }
      issued.put(invoice, done);
    }

    List<String> creditNotes = new ArrayList<>();
    for (Map.Entry<InvoicePlan, Map<String, Object>> e : issued.entrySet()) {
      Credit credit = e.getKey().credit();
      if (credit == null) {
        continue;
      }
      Map<String, Object> invoice = e.getValue();
      Map<String, Object> settings =
          expect(api, "GET", "/api/me/billing-settings", null, 200).json();
      Map<String, Object> body = new LinkedHashMap<>();
      body.put("scope", credit.scope());
      if ("lines".equals(credit.scope())) {
        body.put("lineIds", freeLineIds(invoice));
      }
      body.put("reasonCode", credit.reasonCode());
      if (credit.reasonText() != null) {
        body.put("reasonText", credit.reasonText());
      }
      body.put(
          "expectedNumber", ((Map<?, ?>) settings.get("numbering")).get("nextCreditNoteNumber"));
      Map<String, Object> note =
          expect(api, "POST", "/api/invoices/" + invoice.get("id") + "/credit-notes", body, 201)
              .json();
      creditNotes.add(String.valueOf(note.get("number")));
    }

    return new Result(
        who,
        settingsWritten,
        servicesCreated,
        profilesWritten,
        null,
        dismissal[0],
        dismissal[1],
        kept,
        numbers,
        drafts,
        payments,
        creditNotes);
  }

  // ---- décisions (pures, testées)

  /**
   * Les réglages relus correspondent-ils au corps du plan ? Champs modifiables seulement ; les
   * modes acceptés sont comparés comme un ensemble.
   */
  static boolean settingsMatch(Map<String, Object> current, Map<String, Object> wanted) {
    for (String key :
        List.of("siret", "addressLines", "displayEmail", "displayPhone", "footerNote")) {
      if (!Objects.equals(current.get(key), wanted.get(key))) {
        return false;
      }
    }
    for (String block : List.of("vat", "numbering", "payment")) {
      if (!(current.get(block) instanceof Map<?, ?> have)
          || !(wanted.get(block) instanceof Map<?, ?> want)) {
        return false;
      }
      for (Map.Entry<?, ?> e : want.entrySet()) {
        Object value = have.get(e.getKey());
        if (e.getValue() instanceof List<?> list) {
          if (!(value instanceof List<?> got) || !new HashSet<>(got).equals(new HashSet<>(list))) {
            return false;
          }
        } else if (!Objects.equals(value, e.getValue())) {
          return false;
        }
      }
    }
    return true;
  }

  /** Le profil relu correspond-il à celui du plan (tarif, adresse, aucun tiers) ? */
  static boolean profileMatches(Map<String, Object> current, Profile wanted) {
    Long rate = current.get("rate") instanceof Number n ? n.longValue() : null;
    Long want = wanted.rate() == null ? null : wanted.rate().longValue();
    return Objects.equals(rate, want)
        && Objects.equals(current.get("addressLines"), wanted.addressLines())
        && current.get("thirdPartyName") == null
        && current.get("thirdPartyAddress") == null;
  }

  /** Corps de {@code POST /api/invoices}. */
  static Map<String, Object> createBody(InvoicePlan invoice, Map<String, String> serviceIds) {
    Map<String, Object> body = new LinkedHashMap<>();
    body.put("patientId", invoice.patientId());
    if (!invoice.sessionIds().isEmpty()) {
      body.put("sessionEntryIds", invoice.sessionIds());
    }
    if (!invoice.lines().isEmpty()) {
      List<Map<String, Object>> lines = new ArrayList<>();
      for (Line l : invoice.lines()) {
        Map<String, Object> line = new LinkedHashMap<>();
        if (l.sessionId() != null) {
          line.put("sessionEntryId", l.sessionId());
        }
        line.put("serviceId", serviceIds.get(l.serviceKey()));
        line.put("label", l.label());
        if (l.on() != null) {
          line.put("occurredOn", l.on().toString());
        }
        line.put("unitPrice", l.unitPrice());
        lines.add(line);
      }
      body.put("lines", lines);
    }
    return body;
  }

  /** Lignes libres (sans séance) d'une facture lue. */
  static List<String> freeLineIds(Map<String, Object> invoice) {
    List<String> ids = new ArrayList<>();
    if (invoice.get("lines") instanceof List<?> lines) {
      for (Object o : lines) {
        if (o instanceof Map<?, ?> line && line.get("sessionEntryId") == null) {
          ids.add(String.valueOf(line.get("id")));
        }
      }
    }
    return ids;
  }

  // ---- lectures

  private static Map<String, String> existingServices(Transport api) {
    Map<String, String> byLabel = new HashMap<>();
    Object list = expect(api, "GET", "/api/me/billing-services", null, 200).json().get("services");
    if (list instanceof List<?> l) {
      for (Object o : l) {
        if (o instanceof Map<?, ?> s) {
          byLabel.put(String.valueOf(s.get("label")), String.valueOf(s.get("id")));
        }
      }
    }
    return byLabel;
  }

  /**
   * Séances de chaque patient : chronologie filtrée sur les séances (toutes les pages) ; chez un
   * patient facturé, les plus récentes sont lues une à une jusqu'à en avoir {@link
   * BillingScenario#materialPerPatient} de kind {@code session} closes (la séance d'accueil, datée
   * de la création du patient, est écartée ici).
   */
  private static List<PatientSessions> readSessions(Transport api, List<String> patients) {
    int invoiced = BillingScenario.invoicedCount(patients.size());
    int perPatient = BillingScenario.materialPerPatient(invoiced);
    List<PatientSessions> out = new ArrayList<>();
    for (int p = 0; p < patients.size(); p++) {
      String patientId = patients.get(p);
      List<Session> newestFirst = timelineSessions(api, patientId);
      List<Session> verified = new ArrayList<>();
      int next = 0;
      if (p < invoiced) {
        while (next < newestFirst.size() && verified.size() < perPatient) {
          Session s = newestFirst.get(next++);
          Map<String, Object> entry =
              expect(api, "GET", "/api/entries/" + s.id(), null, 200).json();
          if (entry.get("session") instanceof Map<?, ?> session
              && "session".equals(session.get("kind"))
              && session.get("closedAt") != null) {
            verified.add(s);
          }
        }
      }
      out.add(
          new PatientSessions(
              patientId, verified, List.copyOf(newestFirst.subList(next, newestFirst.size()))));
    }
    return out;
  }

  /** Séances de la chronologie d'un patient, de la plus récente à la plus ancienne. */
  private static List<Session> timelineSessions(Transport api, String patientId) {
    List<Session> sessions = new ArrayList<>();
    String cursor = null;
    do {
      String path =
          "/api/patients/"
              + patientId
              + "/timeline?types=session&limit=200&includePrivate=true"
              + (cursor == null ? "" : "&cursor=" + Runner.encode(cursor));
      Map<String, Object> page = expect(api, "GET", path, null, 200).json();
      if (page.get("items") instanceof List<?> items) {
        for (Object o : items) {
          if (o instanceof Map<?, ?> item
              && "session".equals(item.get("type"))
              && item.get("occurred") instanceof Map<?, ?> occurred
              && occurred.get("from") != null) {
            LocalDate day =
                Instant.parse(String.valueOf(occurred.get("from")))
                    .atZone(BillingScenario.ZONE)
                    .toLocalDate();
            sessions.add(new Session(String.valueOf(item.get("id")), day));
          }
        }
      }
      cursor = page.get("nextCursor") == null ? null : page.get("nextCursor").toString();
    } while (cursor != null);
    return sessions;
  }

  // ---- écarts

  /**
   * Écarte les séances ({@code POST …/dismiss}, idempotent), réparties sur plusieurs sessions au
   * besoin. {@code 404 SESSION_NOT_BILLABLE} (séance d'accueil, de contact ou ouverte) et {@code
   * 409 SESSION_ALREADY_INVOICED} sont tolérés et comptés à part.
   *
   * @return écartées, ignorées
   */
  private static int[] dismiss(
      Transport main, Supplier<Transport> extraSession, int workers, List<String> ids) {
    int sessions =
        Math.max(
            1,
            Math.min(
                Math.max(1, workers),
                (ids.size() + DISMISS_PER_SESSION - 1) / DISMISS_PER_SESSION));
    AtomicInteger dismissed = new AtomicInteger();
    AtomicInteger ignored = new AtomicInteger();
    List<Transport> transports = new ArrayList<>();
    transports.add(main);
    for (int i = 1; i < sessions; i++) {
      transports.add(extraSession.get());
    }
    ExecutorService pool = Executors.newFixedThreadPool(sessions);
    List<Future<?>> futures = new ArrayList<>();
    for (int w = 0; w < sessions; w++) {
      Transport t = transports.get(w);
      int worker = w;
      futures.add(
          pool.submit(
              () -> {
                for (int i = worker; i < ids.size(); i += sessions) {
                  String path = "/api/billing/billable-sessions/" + ids.get(i) + "/dismiss";
                  Response r = t.call("POST", path, null);
                  if (r.status() == 204) {
                    dismissed.incrementAndGet();
                  } else if (r.status() == 404 || r.status() == 409) {
                    ignored.incrementAndGet();
                  } else {
                    throw new ApiClient.ApiException("POST", path, r);
                  }
                }
              }));
    }
    pool.shutdown();
    for (Future<?> f : futures) {
      try {
        f.get();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new SeedException("Interrompu", e);
      } catch (ExecutionException e) {
        throw e.getCause() instanceof RuntimeException re
            ? re
            : new SeedException(String.valueOf(e.getCause()), e.getCause());
      }
    }
    return new int[] {dismissed.get(), ignored.get()};
  }

  // ---- outils

  private static String idOf(Response r) {
    return String.valueOf(r.json().get("id"));
  }

  private static Response expect(
      Transport api, String method, String path, Object body, int status) {
    Response r = api.call(method, path, body);
    if (r.status() != status) {
      throw new ApiClient.ApiException(method, path, r);
    }
    return r;
  }
}
