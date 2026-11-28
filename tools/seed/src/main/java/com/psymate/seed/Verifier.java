package com.psymate.seed;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Contrôle final en LECTURE SEULE, par l'API : pour chaque patient, pagine la timeline (200 par
 * page, entrées privées comprises) et vérifie que {@code authorType} vaut « practitioner » partout
 * et que toute entrée autre qu'une séance porte un {@code sessionId} (E5.5, A11). Lit aussi le
 * Profil 360 ({@code GET /api/patients/{id}/profile-items}) et vérifie le tri de J3 et la règle de
 * période (M13-03), et la facturation de Claire et de Karim (M15-12, {@link #verifyBilling}).
 */
public final class Verifier {

  /** Résultat du contrôle. */
  public record Report(int patients, int entries, int profileItems, List<String> violations) {

    public boolean ok() {
      return violations.isEmpty();
    }

    public String describe() {
      if (ok()) {
        return "Contrôle : %d entrées, author_type = practitioner partout, session_id présent partout ; %d informations de profil, triées, période seulement dans history : OK"
            .formatted(entries, profileItems);
      }
      StringBuilder sb =
          new StringBuilder(
              "Contrôle : %d entrées, %d violation(s) :".formatted(entries, violations.size()));
      violations.stream().limit(30).forEach(v -> sb.append("\n  - ").append(v));
      return sb.toString();
    }
  }

  private Verifier() {}

  /**
   * @param patients identifiant de patient vers le client (session) de son praticien
   */
  public static Report verify(Map<String, ApiClient> patients) {
    List<String> violations = new ArrayList<>();
    int total = 0;
    int profileItems = 0;
    for (Map.Entry<String, ApiClient> e : patients.entrySet()) {
      String patientId = e.getKey();
      ApiClient api = e.getValue();
      String cursor = null;
      do {
        String path =
            "/api/patients/%s/timeline?limit=200&includePrivate=true%s"
                .formatted(patientId, cursor == null ? "" : "&cursor=" + Runner.encode(cursor));
        Map<String, Object> page = api.get(path, 200).json();
        if (page.get("items") instanceof List<?> items) {
          for (Object o : items) {
            if (!(o instanceof Map<?, ?> item)) {
              continue;
            }
            total++;
            Object type = item.get("type");
            if (!"practitioner".equals(item.get("authorType"))) {
              violations.add(
                  "patient %s, entrée %s : authorType = %s"
                      .formatted(patientId, item.get("id"), item.get("authorType")));
            }
            if (!"session".equals(type) && item.get("sessionId") == null) {
              violations.add(
                  "patient %s, entrée %s (%s) : sessionId absent"
                      .formatted(patientId, item.get("id"), type));
            }
          }
        }
        cursor = page.get("nextCursor") == null ? null : page.get("nextCursor").toString();
      } while (cursor != null);
      profileItems += checkProfile(patientId, api, violations);
    }
    return new Report(patients.size(), total, profileItems, violations);
  }

  private static final List<String> CATEGORIES =
      List.of("history", "family", "health", "values_goals");

  /**
   * Tri de J3 : rubrique dans l'ordre {@link #CATEGORIES} ; dans {@code history}, {@code
   * periodYear} croissant (absents en dernier) puis {@code createdAt} ; ailleurs {@code createdAt}.
   *
   * @return le nombre d'informations lues
   */
  private static int checkProfile(String patientId, ApiClient api, List<String> violations) {
    Map<String, Object> profile =
        api.get("/api/patients/%s/profile-items".formatted(patientId), 200).json();
    if (!patientId.equals(String.valueOf(profile.get("patientId")))) {
      violations.add("patient %s : profil d'un autre patient".formatted(patientId));
    }
    if (!(profile.get("items") instanceof List<?> items)) {
      violations.add("patient %s : profil sans items".formatted(patientId));
      return 0;
    }
    Map<?, ?> previous = null;
    for (Object o : items) {
      if (!(o instanceof Map<?, ?> item)) {
        continue;
      }
      if (!CATEGORIES.contains(item.get("category"))) {
        violations.add(
            "patient %s, profil %s : rubrique %s"
                .formatted(patientId, item.get("id"), item.get("category")));
        continue;
      }
      if (!"history".equals(item.get("category"))
          && (item.get("periodLabel") != null || item.get("periodYear") != null)) {
        violations.add(
            "patient %s, profil %s : période hors de history".formatted(patientId, item.get("id")));
      }
      if (previous != null && compare(previous, item) > 0) {
        violations.add(
            "patient %s, profil %s : rangé après %s, tri de J3 non respecté"
                .formatted(patientId, item.get("id"), previous.get("id")));
      }
      previous = item;
    }
    return items.size();
  }

  private static int compare(Map<?, ?> a, Map<?, ?> b) {
    int byCategory =
        Integer.compare(
            CATEGORIES.indexOf(a.get("category")), CATEGORIES.indexOf(b.get("category")));
    if (byCategory != 0) {
      return byCategory;
    }
    if ("history".equals(a.get("category"))) {
      Long ya = a.get("periodYear") instanceof Number n ? n.longValue() : null;
      Long yb = b.get("periodYear") instanceof Number n ? n.longValue() : null;
      if (ya == null && yb != null) {
        return 1;
      }
      if (ya != null && yb == null) {
        return -1;
      }
      if (ya != null && !ya.equals(yb)) {
        return Long.compare(ya, yb);
      }
    }
    return Instant.parse(String.valueOf(a.get("createdAt")))
        .compareTo(Instant.parse(String.valueOf(b.get("createdAt"))));
  }

  // ---- facturation (M15-12)

  /** Cases de {@code GET /api/billing/summary} qui doivent être non nulles. */
  static final List<String> SUMMARY_NON_ZERO =
      List.of(
          "collected",
          "paymentCount",
          "outstanding",
          "outstandingCount",
          "overdue",
          "overdueCount",
          "billableCount",
          "billableAmount");

  /**
   * Cases du mois courant : exigées seulement au passage qui a écrit les factures (paiements reçus
   * aujourd'hui) ; un mois plus tard elles retombent à 0 sans que le seed puisse rien réécrire, et
   * ne donnent alors qu'un avertissement.
   */
  static final List<String> SUMMARY_MONTHLY = List.of("collected", "paymentCount");

  static final List<String> STATUSES = List.of("draft", "due", "partial", "paid", "void");

  static final List<String> MODES = List.of("cash", "cheque", "transfer", "card", "other");

  /** Résultat du contrôle de la facturation d'un praticien. */
  public record BillingReport(
      String who,
      Map<String, Object> summary,
      Map<String, Integer> statuses,
      int creditNotes,
      List<String> violations,
      List<String> warnings) {

    public boolean ok() {
      return violations.isEmpty();
    }

    public String describe() {
      StringBuilder sb =
          new StringBuilder("Contrôle de la facturation de ")
              .append(who)
              .append(" : factures par statut ")
              .append(statuses)
              .append(", ")
              .append(creditNotes)
              .append(" avoir(s) ; chiffres ");
      List<String> figures = new ArrayList<>();
      for (String key : SUMMARY_NON_ZERO) {
        figures.add(key + " " + summary.get(key));
      }
      figures.add("billableWithoutRate " + summary.get("billableWithoutRate"));
      sb.append(String.join(", ", figures));
      warnings.forEach(w -> sb.append(" ; avertissement : ").append(w));
      if (ok()) {
        return sb.append(" : OK").toString();
      }
      sb.append(" ; ").append(violations.size()).append(" violation(s) :");
      violations.forEach(v -> sb.append("\n  - ").append(v));
      return sb.toString();
    }
  }

  /**
   * Lecture seule : {@code GET /api/billing/summary}, toutes les pages de {@code GET /api/invoices}
   * et les totaux de {@code GET /api/payments}.
   *
   * @param invoicesWritten vrai si ce passage a écrit les factures : les cases du mois courant
   *     ({@link #SUMMARY_MONTHLY}) sont alors exigées, sinon elles ne donnent qu'un avertissement
   */
  public static BillingReport verifyBilling(String who, ApiClient api, boolean invoicesWritten) {
    Map<String, Object> summary = api.get("/api/billing/summary", 200).json();
    List<Map<?, ?>> invoices = new ArrayList<>();
    String cursor = null;
    do {
      Map<String, Object> page =
          api.get(
                  "/api/invoices?limit=100"
                      + (cursor == null ? "" : "&cursor=" + Runner.encode(cursor)),
                  200)
              .json();
      if (page.get("items") instanceof List<?> items) {
        for (Object o : items) {
          if (o instanceof Map<?, ?> m) {
            invoices.add(m);
          }
        }
      }
      cursor = page.get("nextCursor") == null ? null : page.get("nextCursor").toString();
    } while (cursor != null);
    Map<String, Object> payments = api.get("/api/payments?limit=1", 200).json();
    Map<String, Object> totals =
        payments.get("totals") instanceof Map<?, ?> t ? castMap(t) : new LinkedHashMap<>();
    return new BillingReport(
        who,
        summary,
        statusCounts(invoices),
        (int) invoices.stream().filter(i -> "credit_note".equals(i.get("kind"))).count(),
        billingProblems(summary, invoices, totals, invoicesWritten),
        billingWarnings(summary, invoicesWritten));
  }

  /** Cases du mois courant nulles quand elles ne sont pas exigées (passage sans écriture). */
  static List<String> billingWarnings(Map<String, Object> summary, boolean invoicesWritten) {
    List<String> warnings = new ArrayList<>();
    if (!invoicesWritten) {
      for (String key : SUMMARY_MONTHLY) {
        if (!(summary.get(key) instanceof Number n) || n.longValue() <= 0) {
          warnings.add(
              "summary."
                  + key
                  + " = "
                  + summary.get(key)
                  + " (aucun paiement ce mois-ci : factures écrites un mois précédent)");
        }
      }
    }
    return warnings;
  }

  /** Nombre de factures (hors avoirs) par statut. */
  static Map<String, Integer> statusCounts(List<Map<?, ?>> invoices) {
    Map<String, Integer> counts = new TreeMap<>();
    for (Map<?, ?> i : invoices) {
      if ("invoice".equals(i.get("kind"))) {
        counts.merge(String.valueOf(i.get("status")), 1, Integer::sum);
      }
    }
    return counts;
  }

  /**
   * Critères de M15-12 : chaque case du résumé non nulle ({@code billableWithoutRate} présent, nul
   * permis : une prestation par défaut existe, aucune séance n'est donc sans tarif) ; chaque statut
   * de L3.2 sur au moins une facture ; une facture en retard ; un avoir qui annule une facture
   * ({@code void}) et un avoir partiel ; un encaissement net positif par chacun des cinq modes. Les
   * cases du mois courant ({@link #SUMMARY_MONTHLY}) ne sont exigées que si {@code
   * invoicesWritten}.
   */
  static List<String> billingProblems(
      Map<String, Object> summary,
      List<Map<?, ?>> invoices,
      Map<String, Object> paymentTotals,
      boolean invoicesWritten) {
    List<String> problems = new ArrayList<>();
    for (String key : SUMMARY_NON_ZERO) {
      if (!invoicesWritten && SUMMARY_MONTHLY.contains(key)) {
        continue;
      }
      if (!(summary.get(key) instanceof Number n) || n.longValue() <= 0) {
        problems.add("summary." + key + " = " + summary.get(key) + ", non nul attendu");
      }
    }
    if (!(summary.get("billableWithoutRate") instanceof Number)) {
      problems.add("summary.billableWithoutRate absent");
    }
    Map<String, Integer> counts = statusCounts(invoices);
    for (String status : STATUSES) {
      if (!counts.containsKey(status)) {
        problems.add("aucune facture " + status);
      }
    }
    if (invoices.stream().noneMatch(i -> Boolean.TRUE.equals(i.get("overdue")))) {
      problems.add("aucune facture en retard");
    }
    Map<String, String> statusByNumber = new LinkedHashMap<>();
    for (Map<?, ?> i : invoices) {
      if ("invoice".equals(i.get("kind")) && i.get("number") != null) {
        statusByNumber.put(String.valueOf(i.get("number")), String.valueOf(i.get("status")));
      }
    }
    boolean full = false;
    boolean partial = false;
    for (Map<?, ?> i : invoices) {
      if ("credit_note".equals(i.get("kind"))) {
        String cancelled = statusByNumber.get(String.valueOf(i.get("cancelsNumber")));
        full |= "void".equals(cancelled);
        partial |= cancelled != null && !"void".equals(cancelled);
      }
    }
    if (!full) {
      problems.add("aucun avoir total (facture void)");
    }
    if (!partial) {
      problems.add("aucun avoir partiel");
    }
    Map<String, Long> byMode = new LinkedHashMap<>();
    if (paymentTotals.get("byMode") instanceof List<?> list) {
      for (Object o : list) {
        if (o instanceof Map<?, ?> m && m.get("amount") instanceof Number n) {
          byMode.put(String.valueOf(m.get("mode")), n.longValue());
        }
      }
    }
    for (String mode : MODES) {
      if (byMode.getOrDefault(mode, 0L) <= 0) {
        problems.add("aucun encaissement par " + mode);
      }
    }
    return problems;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> castMap(Map<?, ?> m) {
    return (Map<String, Object>) m;
  }
}
