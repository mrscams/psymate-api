package com.psymate.seed;

import com.psymate.seed.Plan.Practitioner;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Facturation de démonstration d'un praticien (M15-12, document L) : générateur pur et
 * déterministe, sans HTTP. À partir des séances closes de ses patients, il dit quels réglages
 * enregistrer, quelles prestations créer, quels patients ont un tarif, quelles séances écarter ou
 * laisser à facturer, et quelles factures écrire, dans l'ordre d'émission.
 *
 * <p>Les factures couvrent chaque statut de L3.2 : deux brouillons ({@code draft}), une facture à
 * régler et une en retard ({@code due}), une payée en partie et une portant un avoir partiel
 * ({@code partial}), cinq payées, une par mode ({@code paid} : espèces, chèque, virement, carte,
 * autre), une annulée par un avoir total ({@code void}). Elles sont émises dans l'ordre
 * chronologique : l'API refuse une date d'émission antérieure à la dernière émise de la même suite,
 * et une date future.
 *
 * <p>Séances : les patients facturés sont les {@value #MAX_INVOICED_PATIENTS} premiers par nom ;
 * leurs séances les plus récentes servent de matière ({@value #MATERIAL} au moins, en plus de la
 * dernière de chacun), les plus anciennes sont écartées (« ne pas facturer ») : sans cela, chaque
 * séance de plusieurs années d'historique écrites par le seed deviendrait « à facturer » (l'écoute
 * de {@code SessionClosed}), alors que l'application ne reprend pas les séances closes avant sa
 * mise en service (L10). Chez un patient non facturé, les séances des {@value #RECENT_DAYS}
 * derniers jours restent à facturer, les autres sont écartées.
 */
public final class BillingScenario {

  /** Fuseau des dates de facturation (celui de l'API, L3.2). */
  public static final ZoneId ZONE = ZoneId.of("Europe/Paris");

  /** Patients qui reçoivent des factures, les premiers par nom affiché. */
  static final int MAX_INVOICED_PATIENTS = 4;

  /** Séances à répartir, au moins, hors la plus récente de chaque patient facturé. */
  static final int MATERIAL = 16;

  /** Séances nécessaires après la plus récente de chaque patient : 10 émises, 2 brouillons, 1. */
  static final int REQUIRED = 13;

  /** Chez un patient non facturé, les séances de ces derniers jours restent à facturer. */
  static final int RECENT_DAYS = 30;

  /** Montant du paiement partiel, en centimes. */
  static final long PARTIAL_PAYMENT = 2000;

  /** Délai de la date d'échéance choisie des factures qui ne doivent pas être en retard. */
  static final int DUE_IN_DAYS = 15;

  private static final DateTimeFormatter FR_DAY = DateTimeFormatter.ofPattern("dd/MM/yyyy");

  /** Rôle d'une facture du plan, dans l'ordre d'émission ; {@link #DRAFT} n'est pas émis. */
  public enum Role {
    PAID_CASH("paid"),
    PAID_CHEQUE("paid"),
    VOID("void"),
    PAID_TRANSFER("paid"),
    OVERDUE("due"),
    CREDITED("partial"),
    PAID_CARD("paid"),
    PARTIAL("partial"),
    PAID_OTHER("paid"),
    DUE("due"),
    DRAFT("draft");

    private final String status;

    Role(String status) {
      this.status = status;
    }

    /** Statut attendu à la fin du seed (L3.2). */
    public String status() {
      return status;
    }
  }

  /** Rôles émis, dans l'ordre d'émission (dates croissantes). */
  static final List<Role> ISSUED =
      List.of(
          Role.PAID_CASH,
          Role.PAID_CHEQUE,
          Role.VOID,
          Role.PAID_TRANSFER,
          Role.OVERDUE,
          Role.CREDITED,
          Role.PAID_CARD,
          Role.PARTIAL,
          Role.PAID_OTHER,
          Role.DUE);

  /** Prestation : clé stable, libellé, durée (peut être nulle), prix en centimes. */
  public record Service(String key, String label, Integer durationMin, int price) {

    public Map<String, Object> body(boolean isDefault) {
      Map<String, Object> b = new LinkedHashMap<>();
      b.put("label", label);
      if (durationMin != null) {
        b.put("durationMin", durationMin);
      }
      b.put("price", price);
      if (isDefault) {
        b.put("isDefault", true);
      }
      return b;
    }
  }

  /** Clés des trois prestations. */
  public static final String STANDARD = "standard";

  public static final String LONG = "long";
  public static final String REPORT = "report";

  /** Séance d'entrée du plan : identifiant et jour (fuseau Europe/Paris). */
  public record Session(String id, LocalDate occurredOn) {}

  /**
   * Séances d'un patient, telles que le seeder les a lues.
   *
   * @param verified séances de kind {@code session} closes vérifiées une à une, de la plus récente
   *     à la plus ancienne (les {@link #materialPerPatient} premières d'un patient facturé ; vide
   *     pour un patient non facturé)
   * @param others séances non vérifiées : chez un patient facturé, celles plus anciennes que la
   *     dernière vérifiée ; chez un autre, toutes (une séance d'accueil ou ouverte y répond 404 à
   *     l'écart, ce que le seeder tolère)
   */
  public record PatientSessions(String patientId, List<Session> verified, List<Session> others) {}

  /** Profil de facturation d'un patient : tarif (peut être nul) et adresse. */
  public record Profile(Integer rate, String addressLines) {

    public Map<String, Object> body() {
      Map<String, Object> b = new LinkedHashMap<>();
      if (rate != null) {
        b.put("rate", rate);
      }
      b.put("addressLines", addressLines);
      return b;
    }
  }

  /**
   * Ligne donnée à la création d'un brouillon ({@code lines[]}) : ligne de séance avec une autre
   * prestation que celle par défaut, ou ligne libre.
   */
  public record Line(
      String sessionId, String serviceKey, String label, int unitPrice, LocalDate on) {}

  /**
   * Paiement d'une facture émise.
   *
   * @param amount centimes ; nul pour le solde (reste dû lu à l'émission)
   * @param atIssue enregistré par l'émission ({@code alreadyPaid}), sinon par {@code POST
   *     /api/invoices/{id}/payments}
   */
  public record Payment(
      String mode,
      Long amount,
      LocalDate receivedOn,
      String reference,
      String note,
      boolean atIssue) {}

  /**
   * Avoir émis après toutes les factures.
   *
   * @param scope {@code full} ou {@code lines} (les lignes libres de la facture)
   */
  public record Credit(String scope, String reasonCode, String reasonText) {}

  /**
   * Une facture à écrire.
   *
   * @param issueDate date d'émission ; nulle pour un brouillon (date prévue par défaut :
   *     aujourd'hui)
   * @param dueTerm {@code date} avec {@code dueOn}, ou nul (échéance des réglages : à réception)
   */
  public record InvoicePlan(
      Role role,
      String patientId,
      List<String> sessionIds,
      List<Line> lines,
      LocalDate issueDate,
      String dueTerm,
      LocalDate dueOn,
      Payment payment,
      Credit credit) {

    public boolean issued() {
      return role != Role.DRAFT;
    }

    /** En retard à la fin du seed : émise, échéance passée, reste dû positif. */
    public boolean overdue(LocalDate today) {
      if (!issued() || !"due".equals(role.status()) && !"partial".equals(role.status())) {
        return false;
      }
      LocalDate effective = dueOn != null ? dueOn : issueDate;
      return effective.isBefore(today);
    }
  }

  /** Plan complet d'un praticien. */
  public record BillingPlan(
      Map<String, Object> settings,
      List<Service> services,
      Map<String, Profile> profiles,
      List<String> dismiss,
      List<String> keepPending,
      String dismissedRecent,
      List<InvoicePlan> invoices) {

    /** Factures d'un rôle, dans l'ordre. */
    public List<InvoicePlan> withRole(Role role) {
      return invoices.stream().filter(i -> i.role() == role).toList();
    }
  }

  private BillingScenario() {}

  // ---- réglages, prestations, profils

  /** Nombre de patients facturés parmi {@code patients}. */
  public static int invoicedCount(int patients) {
    return Math.min(MAX_INVOICED_PATIENTS, patients);
  }

  /**
   * Séances de matière lues par patient facturé : la plus récente, qui reste à facturer, plus sa
   * part des {@value #MATERIAL} séances à répartir entre factures, écart et reste.
   */
  public static int materialPerPatient(int invoicedPatients) {
    if (invoicedPatients < 1) {
      return 0;
    }
    return 1 + (MATERIAL + invoicedPatients - 1) / invoicedPatients;
  }

  /** SIRET factice : 13 chiffres choisis puis la clé de Luhn de l'ensemble (contrôle de L5.1). */
  public static String siret(Practitioner who) {
    String base = who == Practitioner.CLAIRE ? "9900012340001" : "9900056780001";
    return base + luhnKey(base);
  }

  /** Chiffre qui, ajouté à droite de {@code digits}, rend la clé de Luhn valide. */
  static int luhnKey(String digits) {
    for (int key = 0; key <= 9; key++) {
      if (luhnValid(digits + key)) {
        return key;
      }
    }
    throw new IllegalStateException("clé de Luhn introuvable");
  }

  /** Contrôle de Luhn, comme l'API ({@code Siret.luhn}). */
  static boolean luhnValid(String digits) {
    int sum = 0;
    boolean doubled = false;
    for (int i = digits.length() - 1; i >= 0; i--) {
      int d = digits.charAt(i) - '0';
      if (d < 0 || d > 9) {
        return false;
      }
      if (doubled) {
        d *= 2;
        if (d > 9) {
          d -= 9;
        }
      }
      sum += d;
      doubled = !doubled;
    }
    return sum % 10 == 0;
  }

  /** Corps exact de {@code PUT /api/me/billing-settings} (tous les blocs, préfixes F et AV). */
  public static Map<String, Object> settings(Practitioner who) {
    boolean claire = who == Practitioner.CLAIRE;
    Map<String, Object> vat = new LinkedHashMap<>();
    vat.put("regime", "health_exempt");
    Map<String, Object> numbering = new LinkedHashMap<>();
    numbering.put("invoicePrefix", "F");
    numbering.put("creditNotePrefix", "AV");
    Map<String, Object> payment = new LinkedHashMap<>();
    payment.put("dueTerm", "on_receipt");
    payment.put("chequePayee", claire ? "Claire Martin" : "Karim Haddad");
    payment.put("acceptedModes", List.of("transfer", "cheque", "cash", "card"));
    payment.put("showBankDetails", false);
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("siret", siret(who));
    s.put(
        "addressLines",
        claire
            ? "Cabinet de psychologie\n14 rue des Exemples\n69003 Lyon"
            : "Cabinet de psychiatrie\n27 avenue des Essais\n69100 Villeurbanne");
    s.put(
        "displayEmail",
        claire ? "cabinet.claire.seed@example.test" : "cabinet.karim.seed@example.test");
    s.put("displayPhone", claire ? "+33 6 39 98 00 01" : "+33 6 39 98 00 02");
    s.put("vat", vat);
    s.put("numbering", numbering);
    s.put("payment", payment);
    s.put("footerNote", "Merci de rappeler le numéro de la facture avec votre règlement.");
    return s;
  }

  /** Trois prestations, la première par défaut. */
  public static List<Service> services(Practitioner who) {
    return who == Practitioner.CLAIRE
        ? List.of(
            new Service(STANDARD, "Séance individuelle", 50, 6000),
            new Service(LONG, "Séance de couple", 80, 9000),
            new Service(REPORT, "Compte rendu écrit", null, 3000))
        : List.of(
            new Service(STANDARD, "Consultation de suivi", 30, 5500),
            new Service(LONG, "Consultation longue", 60, 8000),
            new Service(REPORT, "Compte rendu écrit", null, 3000));
  }

  /** Tarif du patient, pour un patient sur trois (le deuxième, le cinquième…). */
  static int patientRate(Practitioner who) {
    return who == Practitioner.CLAIRE ? 5000 : 4500;
  }

  private static final List<String> STREETS =
      List.of(
          "rue des Tilleuls",
          "avenue des Platanes",
          "rue du Moulin",
          "place des Érables",
          "chemin des Vignes",
          "rue de la Fontaine");

  /**
   * Profils de facturation : patient d'indice {@code i % 3 == 0} une adresse, {@code i % 3 == 1}
   * une adresse et un tarif, {@code i % 3 == 2} rien (tarif de la prestation par défaut).
   */
  static Map<String, Profile> profiles(Practitioner who, List<String> patientIds) {
    Map<String, Profile> out = new LinkedHashMap<>();
    for (int i = 0; i < patientIds.size(); i++) {
      if (i % 3 == 2) {
        continue;
      }
      String address =
          (3 + 7 * i % 90)
              + " "
              + STREETS.get(i % STREETS.size())
              + "\n"
              + (who == Practitioner.CLAIRE ? "69007 Lyon" : "69100 Villeurbanne");
      out.put(patientIds.get(i), new Profile(i % 3 == 1 ? patientRate(who) : null, address));
    }
    return out;
  }

  // ---- plan

  /**
   * @param patients patients actifs du seed du praticien, triés par nom affiché ; les {@link
   *     #invoicedCount} premiers portent leurs séances vérifiées
   * @param today jour courant à Paris
   * @throws IllegalStateException s'il n'y a pas assez de séances closes pour tous les statuts
   */
  public static BillingPlan plan(
      Practitioner who, List<PatientSessions> patients, LocalDate today) {
    List<String> ids = patients.stream().map(PatientSessions::patientId).toList();
    int invoiced = invoicedCount(patients.size());
    int perPatient = materialPerPatient(invoiced);
    List<String> dismiss = new ArrayList<>();
    List<String> keepPending = new ArrayList<>();
    record Material(Session session, int patient) {}
    List<Material> pool = new ArrayList<>();
    for (int p = 0; p < patients.size(); p++) {
      PatientSessions ps = patients.get(p);
      if (p < invoiced) {
        List<Session> newestFirst = newestFirst(ps.verified());
        List<Session> material = newestFirst.subList(0, Math.min(perPatient, newestFirst.size()));
        if (!material.isEmpty()) {
          // la plus récente de chaque patient facturé reste à facturer
          keepPending.add(material.get(0).id());
          for (Session s : material.subList(1, material.size())) {
            pool.add(new Material(s, p));
          }
        }
        for (Session s : newestFirst.subList(material.size(), newestFirst.size())) {
          dismiss.add(s.id());
        }
        for (Session s : newestFirst(ps.others())) {
          dismiss.add(s.id());
        }
      } else {
        LocalDate cutoff = today.minusDays(RECENT_DAYS);
        for (Session s : newestFirst(ps.others())) {
          (s.occurredOn().isBefore(cutoff) ? dismiss : keepPending).add(s.id());
        }
      }
    }
    if (pool.size() < REQUIRED) {
      throw new IllegalStateException(
          "Facturation de "
              + who
              + " : "
              + pool.size()
              + " séance(s) closes disponibles, "
              + REQUIRED
              + " nécessaires (après la plus récente de chaque patient facturé).");
    }
    // du plus ancien au plus récent ; à égalité, patient puis identifiant (ordre stable)
    pool.sort(
        Comparator.comparing((Material m) -> m.session().occurredOn())
            .thenComparingInt(Material::patient)
            .thenComparing(m -> m.session().id()));
    int n = pool.size();
    Material recentDismissed = pool.get(n - 1);
    Material draftNewer = pool.get(n - 2);
    Material draftOlder = pool.get(n - 3);
    List<Material> issuedMaterial = pool.subList(n - 3 - ISSUED.size(), n - 3);
    for (Material m : pool.subList(0, n - 3 - ISSUED.size())) {
      keepPending.add(m.session().id());
    }
    dismiss.add(recentDismissed.session().id());

    List<InvoicePlan> invoices = new ArrayList<>();
    LocalDate previous = null;
    LocalDate dueOn = today.plusDays(DUE_IN_DAYS);
    for (int i = 0; i < ISSUED.size(); i++) {
      Role role = ISSUED.get(i);
      Material m = issuedMaterial.get(i);
      Session s = m.session();
      LocalDate issue = s.occurredOn().plusDays(1);
      if (issue.isAfter(today)) {
        issue = today;
      }
      LocalDate previousIssue = previous;
      if (previous != null && issue.isBefore(previous)) {
        issue = previous;
      }
      previous = issue;
      String patient = ids.get(m.patient());
      List<Line> lines = List.of();
      String dueTerm = null;
      LocalDate due = null;
      Payment payment = null;
      Credit credit = null;
      switch (role) {
        case PAID_CASH -> payment = new Payment("cash", null, issue, null, null, true);
        case PAID_CHEQUE ->
            payment =
                new Payment(
                    "cheque",
                    null,
                    min(issue.plusDays(4), today),
                    "Chèque n° 4521873",
                    null,
                    false);
        case VOID ->
            credit =
                new Credit("full", "wrong_recipient", "Facture adressée par erreur au patient");
        case PAID_TRANSFER ->
            payment =
                new Payment(
                    "transfer", null, min(issue.plusDays(6), today), "Virement SEPA", null, false);
        case OVERDUE -> {
          // échéance des réglages (à réception) : en retard dès le lendemain de l'émission. Si sa
          // séance date d'hier ou d'aujourd'hui, elle est émise hier (au plus tôt à la date de la
          // précédente) ; impossible seulement si la précédente est déjà émise aujourd'hui, car
          // l'API refuse une émission antérieure à la dernière de la suite.
          if (!issue.isBefore(today)) {
            LocalDate before = previousIssue;
            LocalDate yesterday = today.minusDays(1);
            if (before != null && !before.isBefore(today)) {
              throw new IllegalStateException(
                  "Facturation de "
                      + who
                      + " : la facture en retard ne peut précéder aujourd'hui, la précédente"
                      + " est déjà émise aujourd'hui.");
            }
            issue = before == null || before.isBefore(yesterday) ? yesterday : before;
            previous = issue;
          }
        }
        case CREDITED -> {
          lines =
              List.of(
                  new Line(
                      null,
                      REPORT,
                      serviceOf(who, REPORT).label(),
                      serviceOf(who, REPORT).price(),
                      s.occurredOn()));
          dueTerm = "date";
          due = dueOn;
          credit = new Credit("lines", "other", "Compte rendu finalement non demandé");
        }
        case PAID_CARD -> payment = new Payment("card", null, issue, null, null, true);
        case PARTIAL -> {
          dueTerm = "date";
          due = dueOn;
          payment = new Payment("cheque", PARTIAL_PAYMENT, today, "Chèque n° 4521902", null, false);
        }
        case PAID_OTHER ->
            payment =
                new Payment(
                    "other",
                    null,
                    today,
                    "CESU",
                    "Réglé en chèque emploi service universel",
                    false);
        case DUE -> {
          dueTerm = "date";
          due = dueOn;
        }
        default -> throw new IllegalStateException(role.name());
      }
      invoices.add(
          new InvoicePlan(
              role, patient, List.of(s.id()), lines, issue, dueTerm, due, payment, credit));
    }
    // brouillons : le plus récent avec la seconde prestation (ligne de séance donnée)
    invoices.add(
        new InvoicePlan(
            Role.DRAFT,
            ids.get(draftOlder.patient()),
            List.of(draftOlder.session().id()),
            List.of(),
            null,
            null,
            null,
            null,
            null));
    Service longService = serviceOf(who, LONG);
    invoices.add(
        new InvoicePlan(
            Role.DRAFT,
            ids.get(draftNewer.patient()),
            List.of(),
            List.of(
                new Line(
                    draftNewer.session().id(),
                    LONG,
                    longService.label() + " du " + FR_DAY.format(draftNewer.session().occurredOn()),
                    longService.price(),
                    null)),
            null,
            null,
            null,
            null,
            null));

    return new BillingPlan(
        settings(who),
        services(who),
        profiles(who, ids),
        List.copyOf(dismiss),
        List.copyOf(keepPending),
        recentDismissed.session().id(),
        List.copyOf(invoices));
  }

  /**
   * Contrôles du plan, sans réseau : chaque statut de L3.2, ordre d'émission, dates passées, aucune
   * séance dans deux factures ni à la fois écartée et facturée.
   */
  public static List<String> problems(BillingPlan plan, LocalDate today) {
    List<String> problems = new ArrayList<>();
    Set<String> statuses = new HashSet<>();
    Set<String> billed = new HashSet<>();
    Set<String> modes = new HashSet<>();
    LocalDate previous = null;
    int overdue = 0;
    for (InvoicePlan i : plan.invoices()) {
      statuses.add(i.role().status());
      List<String> sessions = new ArrayList<>(i.sessionIds());
      i.lines().stream()
          .filter(l -> l.sessionId() != null)
          .forEach(l -> sessions.add(l.sessionId()));
      if (sessions.isEmpty()) {
        problems.add(i.role() + " : aucune séance");
      }
      for (String s : sessions) {
        if (!billed.add(s)) {
          problems.add(i.role() + " : séance " + s + " déjà facturée");
        }
      }
      if (i.issued()) {
        if (i.issueDate() == null || i.issueDate().isAfter(today)) {
          problems.add(i.role() + " : date d'émission " + i.issueDate());
        } else if (previous != null && i.issueDate().isBefore(previous)) {
          problems.add(i.role() + " : émise avant la précédente");
        }
        previous = i.issueDate();
        if (i.overdue(today)) {
          overdue++;
        }
      } else if (i.issueDate() != null || i.payment() != null || i.credit() != null) {
        problems.add("brouillon avec émission, paiement ou avoir");
      }
      if (i.payment() != null) {
        if (i.payment().receivedOn().isAfter(today)) {
          problems.add(i.role() + " : paiement daté du futur");
        }
        if (i.payment().amount() == null) {
          modes.add(i.payment().mode());
        }
      }
      if ("date".equals(i.dueTerm()) && (i.dueOn() == null || i.dueOn().isBefore(i.issueDate()))) {
        problems.add(i.role() + " : échéance avant l'émission");
      }
    }
    for (String status : List.of("draft", "due", "partial", "paid", "void")) {
      if (!statuses.contains(status)) {
        problems.add("aucune facture " + status);
      }
    }
    for (String mode : List.of("cash", "cheque", "transfer", "card", "other")) {
      if (!modes.contains(mode)) {
        problems.add("aucune facture payée par " + mode);
      }
    }
    if (overdue != 1) {
      problems.add(overdue + " facture(s) en retard, 1 attendue");
    }
    for (String s : plan.dismiss()) {
      if (billed.contains(s) || plan.keepPending().contains(s)) {
        problems.add("séance " + s + " écartée et facturée ou laissée à facturer");
      }
    }
    for (String s : plan.keepPending()) {
      if (billed.contains(s)) {
        problems.add("séance " + s + " laissée à facturer et facturée");
      }
    }
    if (plan.keepPending().isEmpty()) {
      problems.add("aucune séance laissée à facturer");
    }
    return problems;
  }

  static Service serviceOf(Practitioner who, String key) {
    return services(who).stream()
        .filter(s -> s.key().equals(key))
        .findFirst()
        .orElseThrow(() -> new IllegalArgumentException(key));
  }

  private static List<Session> newestFirst(List<Session> sessions) {
    List<Session> sorted = new ArrayList<>(sessions);
    sorted.sort(Comparator.comparing(Session::occurredOn).thenComparing(Session::id).reversed());
    return sorted;
  }

  private static LocalDate min(LocalDate a, LocalDate b) {
    return a.isBefore(b) ? a : b;
  }
}
