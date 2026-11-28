package com.psymate.seed;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.psymate.seed.BillingScenario.BillingPlan;
import com.psymate.seed.BillingScenario.InvoicePlan;
import com.psymate.seed.BillingScenario.PatientSessions;
import com.psymate.seed.BillingScenario.Profile;
import com.psymate.seed.BillingScenario.Role;
import com.psymate.seed.BillingScenario.Session;
import com.psymate.seed.Plan.Practitioner;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * La facturation de démonstration est pure : ces tests vérifient sans réseau les critères de M15-12
 * qui dépendent du plan (chaque statut de L3.2, un paiement par mode, une facture en retard, un
 * avoir partiel et un avoir total, émission chronologique, séances laissées à facturer), son
 * déterminisme, le SIRET factice, et les décisions d'idempotence du seeder et du contrôle final.
 */
class BillingScenarioTest {

  /**
   * Séances fictives d'un patient : toutes les 7 à 21 jours, de la veille à {@code years} ans en
   * arrière, de la plus récente à la plus ancienne.
   */
  private static List<Session> sessions(String patient, LocalDate today, int years, long seed) {
    Random rnd = new Random(seed);
    List<Session> out = new ArrayList<>();
    LocalDate day = today.minusDays(1 + rnd.nextInt(10));
    int n = 0;
    while (day.isAfter(today.minusYears(years))) {
      out.add(new Session(patient + "-s" + n++, day));
      day = day.minusDays(7 + rnd.nextInt(15));
    }
    return out;
  }

  /** Patients comme les lit le seeder : vérifiées pour les facturés, le reste non vérifié. */
  private static List<PatientSessions> patients(int count, LocalDate today, long seed) {
    int invoiced = BillingScenario.invoicedCount(count);
    int perPatient = BillingScenario.materialPerPatient(invoiced);
    List<PatientSessions> out = new ArrayList<>();
    for (int p = 0; p < count; p++) {
      String id = "p" + p;
      List<Session> all = sessions(id, today, 1 + p % 4, seed * 31 + p);
      // la séance d'accueil, datée du jour de la création du patient, n'est jamais vérifiée
      if (p < invoiced) {
        int cut = Math.min(perPatient, all.size());
        out.add(new PatientSessions(id, all.subList(0, cut), all.subList(cut, all.size())));
      } else {
        List<Session> others = new ArrayList<>(all);
        others.add(0, new Session(id + "-intake", today));
        out.add(new PatientSessions(id, List.of(), others));
      }
    }
    return out;
  }

  @ParameterizedTest
  @CsvSource({
    "CLAIRE, 2026-11-28, 2, 20261101",
    "KARIM, 2026-11-28, 3, 20261101",
    "CLAIRE, 2026-12-01, 1, 7",
    "KARIM, 2027-01-03, 4, 3",
    "CLAIRE, 2026-11-28, 40, 20261102",
    "KARIM, 2027-03-31, 63, 11"
  })
  void everyStatusModeAndCreditIsPlanned(Practitioner who, LocalDate today, int count, long seed) {
    BillingPlan plan = BillingScenario.plan(who, patients(count, today, seed), today);

    assertEquals(List.of(), BillingScenario.problems(plan, today));
    Map<String, Long> byStatus =
        plan.invoices().stream()
            .collect(
                Collectors.groupingBy(i -> i.role().status(), TreeMap::new, Collectors.counting()));
    assertEquals(Map.of("draft", 2L, "due", 2L, "partial", 2L, "paid", 5L, "void", 1L), byStatus);
    assertEquals(1, plan.invoices().stream().filter(i -> i.overdue(today)).count());
    assertEquals(
        Set.of("cash", "cheque", "transfer", "card", "other"),
        plan.invoices().stream()
            .filter(i -> i.role().status().equals("paid"))
            .map(i -> i.payment().mode())
            .collect(Collectors.toSet()));
    assertEquals("full", plan.withRole(Role.VOID).get(0).credit().scope());
    assertEquals("lines", plan.withRole(Role.CREDITED).get(0).credit().scope());
    assertEquals(1, plan.withRole(Role.CREDITED).get(0).lines().size());
    // au moins un paiement reçu ce mois-ci : summary.collected et paymentCount non nuls
    assertTrue(
        plan.invoices().stream()
            .anyMatch(
                i ->
                    i.payment() != null
                        && YearMonth.from(i.payment().receivedOn()).equals(YearMonth.from(today))));
    // émission chronologique, jamais dans le futur, séances antérieures à l'émission
    LocalDate previous = LocalDate.MIN;
    for (InvoicePlan i : plan.invoices()) {
      if (!i.issued()) {
        assertNull(i.issueDate());
        continue;
      }
      assertFalse(i.issueDate().isBefore(previous), i.role() + " avant la précédente");
      assertFalse(i.issueDate().isAfter(today));
      previous = i.issueDate();
    }
    assertFalse(plan.keepPending().isEmpty());
    assertTrue(plan.dismiss().contains(plan.dismissedRecent()));
  }

  @Test
  void planIsDeterministic() {
    LocalDate today = LocalDate.of(2026, 11, 28);
    BillingPlan a = BillingScenario.plan(Practitioner.CLAIRE, patients(2, today, 5), today);
    BillingPlan b = BillingScenario.plan(Practitioner.CLAIRE, patients(2, today, 5), today);
    assertEquals(a, b);
    assertNotEquals(
        a.invoices(),
        BillingScenario.plan(Practitioner.CLAIRE, patients(2, today, 6), today).invoices());
  }

  @Test
  void oldHistoryIsDismissedAndRecentSessionsStayBillable() {
    LocalDate today = LocalDate.of(2026, 11, 28);
    List<PatientSessions> patients = patients(6, today, 9);
    BillingPlan plan = BillingScenario.plan(Practitioner.KARIM, patients, today);
    Set<String> billed = new HashSet<>();
    for (InvoicePlan i : plan.invoices()) {
      billed.addAll(i.sessionIds());
      i.lines().stream().filter(l -> l.sessionId() != null).forEach(l -> billed.add(l.sessionId()));
    }
    // patients facturés : les quatre premiers ; leur séance la plus récente reste à facturer
    for (int p = 0; p < 4; p++) {
      PatientSessions ps = patients.get(p);
      assertTrue(plan.keepPending().contains(ps.verified().get(0).id()));
      ps.others().forEach(s -> assertTrue(plan.dismiss().contains(s.id()), s.id()));
    }
    // patients non facturés : 30 derniers jours à facturer, le reste écarté, rien facturé
    LocalDate cutoff = today.minusDays(BillingScenario.RECENT_DAYS);
    for (int p = 4; p < 6; p++) {
      for (Session s : patients.get(p).others()) {
        assertFalse(billed.contains(s.id()));
        assertTrue(
            (s.occurredOn().isBefore(cutoff) ? plan.dismiss() : plan.keepPending())
                .contains(s.id()),
            s.id());
      }
    }
    assertEquals(12, billed.size());
  }

  @Test
  void tooFewClosedSessionsIsRefused() {
    LocalDate today = LocalDate.of(2026, 11, 28);
    List<Session> few = sessions("p0", today, 1, 1).subList(0, 10);
    List<PatientSessions> patients = List.of(new PatientSessions("p0", few, List.of()));
    assertThrows(
        IllegalStateException.class,
        () -> BillingScenario.plan(Practitioner.CLAIRE, patients, today));
  }

  @Test
  void settingsAreCompleteWithAFictitiousLuhnValidSiret() {
    // numéro factice, clé de Luhn calculée à la main
    assertTrue(BillingScenario.luhnValid("12345678900015"));
    assertFalse(BillingScenario.luhnValid("12345678900016"));
    for (Practitioner who : Practitioner.values()) {
      String siret = BillingScenario.siret(who);
      assertEquals(14, siret.length());
      assertTrue(siret.chars().allMatch(Character::isDigit));
      assertTrue(BillingScenario.luhnValid(siret), siret);
      Map<String, Object> s = BillingScenario.settings(who);
      assertEquals(siret, s.get("siret"));
      assertEquals("health_exempt", ((Map<?, ?>) s.get("vat")).get("regime"));
      assertTrue(String.valueOf(s.get("displayEmail")).endsWith("@example.test"));
      assertTrue(String.valueOf(s.get("addressLines")).contains("\n"));
      Map<?, ?> payment = (Map<?, ?>) s.get("payment");
      assertEquals(List.of("transfer", "cheque", "cash", "card"), payment.get("acceptedModes"));
      assertEquals(3, BillingScenario.services(who).size());
    }
    // valeurs documentées dans tools/seed/README.md (e2e du web)
    assertEquals("99000123400014", BillingScenario.siret(Practitioner.CLAIRE));
    assertEquals("99000567800018", BillingScenario.siret(Practitioner.KARIM));
  }

  @Test
  void onePatientInThreeHasARate() {
    Map<String, Profile> profiles =
        BillingScenario.profiles(Practitioner.CLAIRE, List.of("a", "b", "c", "d", "e"));
    assertEquals(Set.of("a", "b", "d", "e"), profiles.keySet());
    assertNull(profiles.get("a").rate());
    assertEquals(5000, profiles.get("b").rate());
    assertNull(profiles.get("d").rate());
    assertEquals(5000, profiles.get("e").rate());
  }

  // ---- décisions d'idempotence du seeder

  @Test
  @SuppressWarnings("unchecked")
  void settingsReadBackMatchTheirPlan() {
    Map<String, Object> wanted = BillingScenario.settings(Practitioner.CLAIRE);
    Map<String, Object> read = new LinkedHashMap<>(wanted);
    read.put("identity", Map.of("name", "Claire Martin"));
    read.put("missing", List.of());
    Map<String, Object> numbering =
        new LinkedHashMap<>((Map<String, Object>) wanted.get("numbering"));
    numbering.put("nextInvoiceNumber", "F-2026-0011");
    numbering.put("locked", true);
    read.put("numbering", numbering);
    Map<String, Object> payment = new LinkedHashMap<>((Map<String, Object>) wanted.get("payment"));
    payment.put("acceptedModes", List.of("cash", "card", "cheque", "transfer"));
    payment.put("ibanLast4", null);
    read.put("payment", payment);
    Map<String, Object> vat = new LinkedHashMap<>((Map<String, Object>) wanted.get("vat"));
    vat.put("mention", "Exonération de TVA, article 261-4-1° du CGI");
    read.put("vat", vat);
    assertTrue(BillingSeeder.settingsMatch(read, wanted));

    read.put("siret", null);
    assertFalse(BillingSeeder.settingsMatch(read, wanted));
    read.put("siret", wanted.get("siret"));
    payment.put("acceptedModes", List.of("transfer", "cheque", "cash"));
    assertFalse(BillingSeeder.settingsMatch(read, wanted));
  }

  @Test
  void profileReadBackMatchesItsPlan() {
    Map<String, Object> read = new LinkedHashMap<>();
    read.put("rate", 5000L);
    read.put("addressLines", "10 rue du Moulin\n69007 Lyon");
    read.put("thirdPartyName", null);
    assertTrue(
        BillingSeeder.profileMatches(read, new Profile(5000, "10 rue du Moulin\n69007 Lyon")));
    assertFalse(
        BillingSeeder.profileMatches(read, new Profile(null, "10 rue du Moulin\n69007 Lyon")));
    read.put("thirdPartyName", "Mutuelle");
    assertFalse(
        BillingSeeder.profileMatches(read, new Profile(5000, "10 rue du Moulin\n69007 Lyon")));
  }

  @Test
  void draftBodiesCarrySessionsAndLines() {
    LocalDate today = LocalDate.of(2026, 11, 28);
    BillingPlan plan = BillingScenario.plan(Practitioner.CLAIRE, patients(2, today, 5), today);
    Map<String, String> services = Map.of("standard", "S1", "long", "S2", "report", "S3");
    InvoicePlan credited = plan.withRole(Role.CREDITED).get(0);
    Map<String, Object> body = BillingSeeder.createBody(credited, services);
    assertEquals(credited.sessionIds(), body.get("sessionEntryIds"));
    Map<?, ?> line = (Map<?, ?>) ((List<?>) body.get("lines")).get(0);
    assertEquals("S3", line.get("serviceId"));
    assertEquals(3000, line.get("unitPrice"));
    assertFalse(line.containsKey("sessionEntryId"));

    InvoicePlan secondDraft = plan.withRole(Role.DRAFT).get(1);
    Map<?, ?> sessionLine =
        (Map<?, ?>) ((List<?>) BillingSeeder.createBody(secondDraft, services).get("lines")).get(0);
    assertEquals("S2", sessionLine.get("serviceId"));
    assertTrue(String.valueOf(sessionLine.get("label")).startsWith("Séance de couple du "));
    assertEquals(secondDraft.lines().get(0).sessionId(), sessionLine.get("sessionEntryId"));
  }

  @Test
  void freeLinesAreTheOnesWithoutSession() {
    Map<String, Object> invoice = new LinkedHashMap<>();
    Map<String, Object> session = new LinkedHashMap<>();
    session.put("id", "L1");
    session.put("sessionEntryId", "S");
    Map<String, Object> free = new LinkedHashMap<>();
    free.put("id", "L2");
    free.put("sessionEntryId", null);
    invoice.put("lines", List.of(session, free));
    assertEquals(List.of("L2"), BillingSeeder.freeLineIds(invoice));
  }

  // ---- contrôle final

  private static Map<String, Object> invoice(String number, String status, boolean overdue) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("kind", "invoice");
    m.put("number", number);
    m.put("status", status);
    m.put("overdue", overdue);
    return m;
  }

  private static Map<String, Object> creditNote(String cancels) {
    Map<String, Object> m = new LinkedHashMap<>();
    m.put("kind", "credit_note");
    m.put("status", "issued");
    m.put("cancelsNumber", cancels);
    return m;
  }

  private static Map<String, Object> summary(long value) {
    Map<String, Object> s = new LinkedHashMap<>();
    for (String key : Verifier.SUMMARY_NON_ZERO) {
      s.put(key, value);
    }
    s.put("billableWithoutRate", 0L);
    return s;
  }

  private static Map<String, Object> totals(List<String> modes) {
    List<Map<String, Object>> byMode = new ArrayList<>();
    for (String mode : modes) {
      Map<String, Object> m = new LinkedHashMap<>();
      m.put("mode", mode);
      m.put("amount", 6000L);
      byMode.add(m);
    }
    return Map.of("byMode", byMode);
  }

  @Test
  void verifierAcceptsTheSeededBillingAndNamesWhatIsMissing() {
    List<Map<?, ?>> invoices =
        new ArrayList<>(
            List.of(
                invoice(null, "draft", false),
                invoice("F-2026-0001", "paid", false),
                invoice("F-2026-0002", "void", false),
                invoice("F-2026-0003", "due", true),
                invoice("F-2026-0004", "partial", false),
                creditNote("F-2026-0002"),
                creditNote("F-2026-0004")));
    List<String> modes = List.of("transfer", "cheque", "cash", "card", "other");
    assertEquals(List.of(), Verifier.billingProblems(summary(1), invoices, totals(modes), true));
    assertEquals(
        Map.of("draft", 1, "due", 1, "partial", 1, "paid", 1, "void", 1),
        Verifier.statusCounts(invoices));

    List<String> problems =
        Verifier.billingProblems(
            summary(0), invoices.subList(0, 3), totals(List.of("cash", "cheque")), true);
    assertTrue(problems.contains("summary.collected = 0, non nul attendu"), problems.toString());
    assertTrue(problems.contains("aucune facture due"));
    assertTrue(problems.contains("aucune facture partial"));
    assertTrue(problems.contains("aucune facture en retard"));
    assertTrue(problems.contains("aucun avoir total (facture void)"));
    assertTrue(problems.contains("aucun avoir partiel"));
    assertTrue(problems.contains("aucun encaissement par card"));
  }

  @Test
  void monthlyFiguresAreRequiredOnlyWhenTheInvoicesWereJustWritten() {
    List<Map<?, ?>> invoices =
        List.of(
            invoice(null, "draft", false),
            invoice("F-2026-0001", "paid", false),
            invoice("F-2026-0002", "void", false),
            invoice("F-2026-0003", "due", true),
            invoice("F-2026-0004", "partial", false),
            creditNote("F-2026-0002"),
            creditNote("F-2026-0004"));
    Map<String, Object> totals = totals(List.of("transfer", "cheque", "cash", "card", "other"));
    // un mois plus tard : rien encaissé ce mois-ci, le reste inchangé
    Map<String, Object> nextMonth = summary(1);
    nextMonth.put("collected", 0L);
    nextMonth.put("paymentCount", 0L);

    List<String> written = Verifier.billingProblems(nextMonth, invoices, totals, true);
    assertEquals(
        List.of(
            "summary.collected = 0, non nul attendu", "summary.paymentCount = 0, non nul attendu"),
        written);
    assertEquals(List.of(), Verifier.billingWarnings(nextMonth, true));

    assertEquals(List.of(), Verifier.billingProblems(nextMonth, invoices, totals, false));
    assertEquals(2, Verifier.billingWarnings(nextMonth, false).size());
    assertEquals(List.of(), Verifier.billingWarnings(summary(1), false));
    // les autres cases restent exigées
    Map<String, Object> noOutstanding = summary(1);
    noOutstanding.put("outstanding", 0L);
    assertEquals(
        List.of("summary.outstanding = 0, non nul attendu"),
        Verifier.billingProblems(noOutstanding, invoices, totals, false));
  }

  /** Un patient facturé : 7 séances anciennes, puis {@code recent} séances datées d'hier. */
  private static List<PatientSessions> lateMaterial(LocalDate today, int old, int recent) {
    List<Session> sessions = new ArrayList<>();
    for (int i = 0; i < recent; i++) {
      sessions.add(new Session("r" + i, today.minusDays(1)));
    }
    for (int i = 0; i < old; i++) {
      sessions.add(new Session("o" + i, today.minusDays(30 - i)));
    }
    return List.of(new PatientSessions("p0", sessions, List.of()));
  }

  @Test
  void overdueInvoiceFallsBackToYesterdayWhenItsSessionIsYesterday() {
    LocalDate today = LocalDate.of(2026, 11, 28);
    // matière de 16 (plus la plus récente) : la facture en retard est la 8e plus ancienne
    BillingPlan plan = BillingScenario.plan(Practitioner.CLAIRE, lateMaterial(today, 7, 10), today);
    InvoicePlan overdue = plan.withRole(Role.OVERDUE).get(0);
    assertEquals(today.minusDays(1), overdue.issueDate());
    assertTrue(overdue.overdue(today));
    assertEquals(List.of(), BillingScenario.problems(plan, today));
  }

  @Test
  void overdueInvoiceIsImpossibleWhenThePreviousOneIsIssuedToday() {
    LocalDate today = LocalDate.of(2026, 11, 28);
    // toutes les séances d'aujourd'hui : chaque émission tombe aujourd'hui
    List<Session> sessions = new ArrayList<>();
    for (int i = 0; i < 17; i++) {
      sessions.add(new Session("t" + i, today));
    }
    List<PatientSessions> patients = List.of(new PatientSessions("p0", sessions, List.of()));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> BillingScenario.plan(Practitioner.CLAIRE, patients, today));
    assertTrue(e.getMessage().contains("déjà émise aujourd'hui"), e.getMessage());
  }
}
