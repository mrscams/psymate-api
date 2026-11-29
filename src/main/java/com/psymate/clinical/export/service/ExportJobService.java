package com.psymate.clinical.export.service;

import com.psymate.clinical.export.repository.ExportJobRepository;
import com.psymate.clinical.export.repository.ExportJobRepository.ExportJobView;
import com.psymate.identity.api.EncryptedStorageFacade;
import com.psymate.identity.api.PractitionerFacade;
import com.psymate.identity.api.PractitionerFacade.PractitionerView;
import com.psymate.shared.problem.ProblemException;
import jakarta.annotation.PreDestroy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Export du compte refusé, suspendu ou actif (fiche 27, G Q18) : demande, suivi, téléchargement
 * signé et purge. La demande insère la ligne {@code export_job} (queued) dans une transaction qui
 * verrouille le praticien (un seul job queued ou running à la fois), puis, la transaction validée,
 * confie le travail à un pool privé : un seul fil, file bornée, fils daemon (pas de
 * {@code @EnableAsync}, pas de TaskExecutor global injecté, comme ContactRequestService).
 *
 * <p>Les URL sont signées par HMAC avec la clé des URL signées des justificatifs : le jeton de
 * suivi lie le job et son praticien, l'URL du fichier lie en plus l'échéance. Comparaison en temps
 * constant.
 *
 * <p>Qui peut suivre et télécharger (audit de novembre 2026, M-7, G Q108) : un compte qui peut se
 * connecter passe par sa session, pour le suivi comme pour le fichier ; le jeton de suivi et le
 * lien signé seuls ne valent que pour un compte refusé ou suspendu, qui n'a pas de session. Le lien
 * du fichier ne vaut qu'une heure ({@link #LINK_TTL}) et chaque lecture du statut en donne un
 * nouveau ; le fichier, lui, reste conservé {@link #RETENTION}. Se déconnecter, changer de mot de
 * passe ou révoquer ses sessions coupe donc l'accès à un export déjà demandé.
 */
@Service
public class ExportJobService {

  /** Durée de vie du fichier après la fin du travail. */
  public static final Duration RETENTION = Duration.ofDays(7);

  /** Durée de vie d'un lien de téléchargement ; le statut en redonne un à chaque lecture. */
  public static final Duration LINK_TTL = Duration.ofHours(1);

  /** Statuts d'un compte sans session possible : seuls ceux-là suivent par jeton (fiche 27). */
  private static final Set<String> SESSIONLESS_STATUSES = Set.of("rejected", "suspended");

  /** Un job queued ou running plus vieux que cela est considéré interrompu (arrêt du serveur). */
  public static final Duration STALE_AFTER = Duration.ofHours(1);

  static final String STATUS_PREFIX = "export-status|";
  static final String FILE_PREFIX = "export-file|";

  private static final Logger LOG = LoggerFactory.getLogger(ExportJobService.class);

  /** Job créé : identifiant et URL de suivi (avec son jeton). */
  public record Requested(UUID jobId, String statusUrl) {}

  /** Vue d'un job pour l'API ; {@code downloadUrl} seulement tant que le fichier est valable. */
  public record JobStatus(
      UUID jobId,
      String status,
      Instant requestedAt,
      Instant finishedAt,
      Instant expiresAt,
      String downloadUrl,
      String error) {}

  /** Fichier prêt à servir. */
  public record ZipFile(String filename, byte[] content) {}

  private final ExportJobRepository jobs;
  private final ExportJobRunner runner;
  private final EncryptedStorageFacade storage;
  private final PractitionerFacade practitioners;
  private final TransactionTemplate tx;
  private final Clock clock;
  private final ThreadPoolExecutor pool =
      new ThreadPoolExecutor(
          1,
          1,
          0L,
          TimeUnit.MILLISECONDS,
          new ArrayBlockingQueue<>(50),
          r -> {
            Thread t = new Thread(r, "account-export");
            t.setDaemon(true);
            return t;
          });

  ExportJobService(
      ExportJobRepository jobs,
      ExportJobRunner runner,
      EncryptedStorageFacade storage,
      PractitionerFacade practitioners,
      TransactionTemplate tx,
      Clock clock) {
    this.jobs = jobs;
    this.runner = runner;
    this.storage = storage;
    this.practitioners = practitioners;
    this.tx = tx;
    this.clock = clock;
  }

  @PreDestroy
  void stop() {
    pool.shutdown();
  }

  // ---- demande

  /**
   * Crée le job et le soumet après validation de la transaction.
   *
   * @param withToken vrai pour un compte identifié par ses identifiants, sans session : son URL de
   *     suivi porte le jeton ; un compte connecté suit par sa session, sans jeton
   * @throws ProblemException 409 EXPORT_IN_PROGRESS si un job est déjà queued ou running
   */
  public Requested request(UUID practitionerId, boolean withToken, ExportTexts texts) {
    UUID id = UUID.randomUUID();
    Instant now = clock.instant();
    tx.executeWithoutResult(
        status -> {
          jobs.lockPractitioner(practitionerId);
          jobs.failStale(practitionerId, now.minus(STALE_AFTER), now);
          if (jobs.hasActive(practitionerId)) {
            throw new ProblemException(
                HttpStatus.CONFLICT,
                "EXPORT_IN_PROGRESS",
                texts.get("error.inProgress.title"),
                texts.get("error.inProgress.detail"));
          }
          jobs.insert(id, practitionerId, now);
        });
    try {
      pool.execute(() -> runner.run(id));
    } catch (RejectedExecutionException e) {
      LOG.error("account export queue full, job {} not started", id);
      jobs.markFailed(id, "export queue full", clock.instant());
    }
    return new Requested(id, withToken ? statusUrl(id, practitionerId) : "/api/me/export/" + id);
  }

  // ---- suivi

  /**
   * Statut du job pour son praticien (principal) ou, si le compte est refusé ou suspendu, pour le
   * porteur de son jeton.
   *
   * @throws ProblemException 404 EXPORT_NOT_FOUND si le job n'existe pas, est à un autre praticien,
   *     ou si le jeton ne correspond pas : l'existence d'un job n'est jamais révélée.
   */
  public JobStatus status(UUID jobId, Optional<UUID> principalId, String token, ExportTexts texts) {
    ExportJobView job = jobs.find(jobId).orElseThrow(() -> notFound(texts));
    boolean owner = principalId.filter(job.practitionerId()::equals).isPresent();
    if (!owner && !(validToken(job, token) && sessionless(job.practitionerId()))) {
      throw notFound(texts);
    }
    Instant now = clock.instant();
    boolean downloadable =
        "done".equals(job.status())
            && job.purgedAt() == null
            && job.expiresAt() != null
            && !now.isAfter(job.expiresAt());
    // Lien court, redonné à chaque lecture du statut ; jamais au-delà de l'échéance du fichier.
    Instant linkExpiry = now.plus(LINK_TTL);
    String url =
        downloadable
            ? fileUrl(
                job.id(),
                job.practitionerId(),
                (linkExpiry.isAfter(job.expiresAt()) ? job.expiresAt() : linkExpiry)
                    .getEpochSecond())
            : null;
    String error = "failed".equals(job.status()) ? texts.get("error.failed.detail") : null;
    return new JobStatus(
        job.id(), job.status(), job.requestedAt(), job.finishedAt(), job.expiresAt(), url, error);
  }

  // ---- téléchargement

  /**
   * Zip déchiffré d'un job terminé. Le lien signé est toujours exigé ; un compte qui peut se
   * connecter doit en plus présenter sa session.
   *
   * @param principalId praticien connecté, s'il y en a un
   * @throws ProblemException 403 SIGNED_URL_INVALID (signature ou échéance falsifiée, job inconnu,
   *     lien de plus d'une heure, ou session du propriétaire absente pour un compte qui peut se
   *     connecter), 410 EXPORT_EXPIRED (échéance du fichier passée ou fichier purgé)
   */
  public ZipFile file(
      UUID jobId, String exp, String sig, Optional<UUID> principalId, ExportTexts texts) {
    ExportJobView job = jobs.find(jobId).orElseThrow(() -> signedUrlInvalid(texts));
    long expEpoch = parseEpoch(exp, texts);
    if (sig == null
        || !constantTimeEquals(fileSignature(job.id(), job.practitionerId(), expEpoch), sig)
        || job.expiresAt() == null
        || job.expiresAt().getEpochSecond() < expEpoch
        || !"done".equals(job.status())) {
      throw signedUrlInvalid(texts);
    }
    Instant now = clock.instant();
    if (job.purgedAt() != null
        || now.isAfter(job.expiresAt())
        || job.storageKey() == null
        || !storage.exists(job.storageKey())) {
      throw new ProblemException(
          HttpStatus.GONE,
          "EXPORT_EXPIRED",
          texts.get("error.expired.title"),
          texts.get("error.expired.detail"));
    }
    // Lien périmé alors que le fichier existe encore : le statut en donne un nouveau.
    if (now.getEpochSecond() > expEpoch) {
      throw signedUrlInvalid(texts);
    }
    boolean owner = principalId.filter(job.practitionerId()::equals).isPresent();
    if (!owner && !sessionless(job.practitionerId())) {
      throw signedUrlInvalid(texts);
    }
    String name =
        "export-psymate-"
            + DateTimeFormatter.BASIC_ISO_DATE.format(
                job.finishedAt().atOffset(ZoneOffset.UTC).toLocalDate())
            + ".zip";
    return new ZipFile(name, storage.get(job.storageKey()));
  }

  // ---- purge

  /**
   * Supprime le fichier chiffré de chaque job terminé dont l'échéance est passée ; la ligne reste,
   * {@code purged_at} est renseigné.
   *
   * @return le nombre de fichiers purgés
   */
  int purgeDue() {
    Instant now = clock.instant();
    List<ExportJobView> due = jobs.dueForPurge(now);
    int purged = 0;
    for (ExportJobView job : due) {
      try {
        if (job.storageKey() != null) {
          storage.delete(job.storageKey());
        }
        jobs.markPurged(job.id(), now);
        purged++;
      } catch (RuntimeException e) {
        LOG.error("account export {} could not be purged", job.id(), e);
      }
    }
    return purged;
  }

  // ---- signatures

  String statusToken(UUID jobId, UUID practitionerId) {
    return storage.sign(STATUS_PREFIX + jobId + "|" + practitionerId);
  }

  private String fileSignature(UUID jobId, UUID practitionerId, long expEpoch) {
    return storage.sign(FILE_PREFIX + jobId + "|" + practitionerId + "|" + expEpoch);
  }

  private String statusUrl(UUID jobId, UUID practitionerId) {
    return "/api/me/export/" + jobId + "?token=" + statusToken(jobId, practitionerId);
  }

  private String fileUrl(UUID jobId, UUID practitionerId, long expEpoch) {
    return "/api/me/export/"
        + jobId
        + "/file?exp="
        + expEpoch
        + "&sig="
        + fileSignature(jobId, practitionerId, expEpoch);
  }

  /** Vrai si le compte est refusé ou suspendu : il ne peut pas ouvrir de session. */
  private boolean sessionless(UUID practitionerId) {
    return practitioners
        .find(practitionerId)
        .map(PractitionerView::verificationStatus)
        .filter(SESSIONLESS_STATUSES::contains)
        .isPresent();
  }

  private boolean validToken(ExportJobView job, String token) {
    return token != null && constantTimeEquals(statusToken(job.id(), job.practitionerId()), token);
  }

  private static boolean constantTimeEquals(String expected, String actual) {
    return MessageDigest.isEqual(
        expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
  }

  private long parseEpoch(String exp, ExportTexts texts) {
    try {
      return Long.parseLong(exp == null ? "" : exp.trim());
    } catch (NumberFormatException e) {
      throw signedUrlInvalid(texts);
    }
  }

  // ---- erreurs

  private static ProblemException notFound(ExportTexts texts) {
    return new ProblemException(
        HttpStatus.NOT_FOUND,
        "EXPORT_NOT_FOUND",
        texts.get("error.notFound.title"),
        texts.get("error.notFound.detail"));
  }

  private static ProblemException signedUrlInvalid(ExportTexts texts) {
    return new ProblemException(
        HttpStatus.FORBIDDEN,
        "SIGNED_URL_INVALID",
        texts.get("error.url.title"),
        texts.get("error.url.detail"));
  }
}
