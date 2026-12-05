package com.psymate.identity.admin.service;

import com.psymate.identity.admin.dto.ActorDto;
import com.psymate.identity.admin.dto.JournalDto;
import com.psymate.identity.admin.dto.JournalItemDto;
import com.psymate.identity.admin.model.AdminCursors;
import com.psymate.identity.admin.model.AdminCursors.Position;
import com.psymate.identity.admin.model.AdminException;
import com.psymate.identity.admin.model.AdminException.FieldError;
import com.psymate.identity.admin.repository.AdminJournalQueries;
import com.psymate.identity.admin.repository.AdminJournalQueries.Filter;
import com.psymate.identity.admin.repository.AdminJournalQueries.JournalRow;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Journal d'administration en lecture seule (fiche 22, M1-14b, G Q29) : décisions et événements de
 * sécurité de la vue admin_journal_v. Aucune écriture, aucune adresse IP, aucune donnée patient.
 */
@Service
@Transactional(readOnly = true)
public class AdminJournalService {

  private static final Pattern KIND = Pattern.compile("^[a-z][a-z0-9_.]{0,63}$");

  private final AdminJournalQueries repo;
  private final JsonMapper json;

  AdminJournalService(AdminJournalQueries repo, JsonMapper json) {
    this.repo = repo;
    this.json = json;
  }

  public JournalDto list(
      String kind,
      String practitionerId,
      String actorId,
      String from,
      String to,
      String cursor,
      Integer page,
      Integer limit) {
    String k = kind == null || kind.isBlank() ? null : kind.trim();
    if (k != null && !KIND.matcher(k).matches()) {
      throw AdminException.fields(
          new FieldError("kind", "INVALID_KIND", "admin.error.journal.kind"));
    }
    UUID practitioner = uuid("practitionerId", practitionerId);
    UUID actor = uuid("actorId", actorId);
    Instant fromAt = date("from", from, false);
    Instant toAt = date("to", to, true);
    Integer number = AdminCursors.page(page, cursor);
    Position position = AdminCursors.decode(cursor);
    int max = AdminCursors.limit(limit);
    Filter filter = new Filter(k, practitioner, actor, fromAt, toAt);
    List<JournalRow> rows = repo.page(filter, position, AdminCursors.offset(number, max), max + 1);
    boolean more = rows.size() > max;
    List<JournalRow> shown = more ? rows.subList(0, max) : rows;
    String next = null;
    if (more) {
      JournalRow last = shown.get(shown.size() - 1);
      next = AdminCursors.encode(last.at(), last.id());
    }
    return new JournalDto(shown.stream().map(this::item).toList(), next, repo.count(filter));
  }

  private JournalItemDto item(JournalRow r) {
    ActorDto actor = r.actorId() == null ? null : new ActorDto(r.actorId(), r.actorName());
    // admin : un administrateur a agi ; practitioner : le compte lui-même ; system : ni l'un ni
    // l'autre.
    String actorType =
        r.actorId() != null ? "admin" : r.practitionerId() != null ? "practitioner" : "system";
    return new JournalItemDto(
        r.id(),
        r.at(),
        r.kind(),
        r.source(),
        actor,
        actorType,
        r.practitionerId(),
        r.practitionerName(),
        r.summary(),
        details(r.detailsJson()));
  }

  private Map<String, Object> details(String jsonText) {
    if (jsonText == null) {
      return Map.of();
    }
    return json.readValue(jsonText, new TypeReference<LinkedHashMap<String, Object>>() {});
  }

  private static UUID uuid(String field, String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    try {
      return UUID.fromString(raw.trim());
    } catch (IllegalArgumentException e) {
      throw AdminException.fields(new FieldError(field, "INVALID_ID", "admin.error.journal.uuid"));
    }
  }

  /** Date-heure ISO 8601 avec fuseau, ou jour AAAA-MM-JJ (début, ou fin de journée pour to). */
  private static Instant date(String field, String raw, boolean endOfDay) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String s = raw.trim();
    try {
      if (s.length() == 10) {
        LocalDate day = LocalDate.parse(s);
        return endOfDay
            ? day.plusDays(1).atStartOfDay().toInstant(ZoneOffset.UTC).minusMillis(1)
            : day.atStartOfDay().toInstant(ZoneOffset.UTC);
      }
      return OffsetDateTime.parse(s).toInstant();
    } catch (DateTimeException e) {
      throw AdminException.fields(
          new FieldError(field, "INVALID_DATE", "admin.error.journal.date"));
    }
  }
}
