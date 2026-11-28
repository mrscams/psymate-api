package com.psymate.billing.repository;

import com.psymate.billing.model.Payment;
import com.psymate.billing.model.PaymentCursor;
import com.psymate.billing.model.PaymentJournalRow;
import com.psymate.billing.model.PaymentTotals;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.transaction.annotation.Transactional;

/** Implémentation du fragment Spring Data {@link PaymentNativeQueries}. */
class PaymentNativeQueriesImpl implements PaymentNativeQueries {

  /**
   * Ligne du journal : le paiement, le numéro et le patient de son document, et {@code partial}
   * (montant inférieur à ce qui restait dû juste avant lui : total moins crédité moins les
   * paiements non annulés de la même facture reçus avant lui). La clause {@code where} est
   * complétée par l'appelant.
   */
  private static final String ROW =
      """
      select p.id, p.invoice_id, i.number, p.kind, p.mode, p.amount_cents, p.received_on,
        p.reference, p.note, p.cancelled_at, i.patient_id,
        (p.kind = 'payment' and p.amount_cents < i.total_cents - i.credited_cents
          - coalesce((select sum(q.amount_cents) from payment q
              where q.invoice_id = p.invoice_id and q.kind = 'payment'
                and q.cancelled_at is null
                and (q.received_on, q.created_at, q.id) < (p.received_on, p.created_at, p.id)),
            0)) as partial
      from payment p
      join invoice i on i.id = p.invoice_id and i.practitioner_id = :practitioner
      where p.practitioner_id = :practitioner
      """;

  @PersistenceContext private EntityManager em;

  @Override
  @Transactional(readOnly = true)
  public List<PaymentJournalRow> journal(
      UUID practitionerId,
      LocalDate from,
      LocalDate to,
      String mode,
      PaymentCursor after,
      int limit) {
    StringBuilder sql = new StringBuilder(ROW);
    Map<String, Object> params = new LinkedHashMap<>();
    period(sql, params, from, to, mode);
    if (after != null) {
      sql.append(
          " and (p.received_on < :cursorDate or (p.received_on = :cursorDate and p.id <"
              + " :cursorId))");
      params.put("cursorDate", after.receivedOn());
      params.put("cursorId", after.id());
    }
    sql.append(" order by p.received_on desc, p.id desc limit :limit");
    params.put("limit", limit + 1);
    return rows(sql.toString(), practitionerId, params);
  }

  @Override
  @Transactional(readOnly = true)
  public PaymentTotals totals(UUID practitionerId, LocalDate from, LocalDate to, String mode) {
    StringBuilder sql =
        new StringBuilder(
            """
            select p.mode,
              count(*) filter (where p.kind = 'payment'),
              count(*) filter (where p.kind = 'refund'),
              coalesce(sum(case when p.kind = 'refund' then -p.amount_cents
                                else p.amount_cents end), 0)
            from payment p
            where p.practitioner_id = :practitioner and p.cancelled_at is null
            """);
    Map<String, Object> params = new LinkedHashMap<>();
    period(sql, params, from, to, mode);
    sql.append(" group by p.mode");
    Query query = em.createNativeQuery(sql.toString()).setParameter("practitioner", practitionerId);
    params.forEach(query::setParameter);
    @SuppressWarnings("unchecked")
    List<Object[]> rows = query.getResultList();
    Map<String, Long> byMode = new HashMap<>();
    int payments = 0;
    int refunds = 0;
    long amount = 0L;
    for (Object[] r : rows) {
      payments += ((Number) r[1]).intValue();
      refunds += ((Number) r[2]).intValue();
      long net = ((Number) r[3]).longValue();
      amount = Math.addExact(amount, net);
      byMode.put((String) r[0], net);
    }
    List<PaymentTotals.ModeAmount> ordered = new ArrayList<>();
    for (String m : Payment.MODES) {
      if (byMode.containsKey(m)) {
        ordered.add(new PaymentTotals.ModeAmount(m, byMode.get(m)));
      }
    }
    return new PaymentTotals(amount, payments, refunds, ordered);
  }

  @Override
  @Transactional(readOnly = true)
  public List<PaymentJournalRow> exportRows(UUID practitionerId, LocalDate from, LocalDate to) {
    StringBuilder sql = new StringBuilder(ROW).append(" and p.cancelled_at is null");
    Map<String, Object> params = new LinkedHashMap<>();
    period(sql, params, from, to, null);
    sql.append(" order by p.received_on, p.created_at, p.id");
    return rows(sql.toString(), practitionerId, params);
  }

  /** Bornes de la période et mode, ajoutés à la clause {@code where}. */
  private static void period(
      StringBuilder sql, Map<String, Object> params, LocalDate from, LocalDate to, String mode) {
    if (from != null) {
      sql.append(" and p.received_on >= :from");
      params.put("from", from);
    }
    if (to != null) {
      sql.append(" and p.received_on <= :to");
      params.put("to", to);
    }
    if (mode != null) {
      sql.append(" and p.mode = :mode");
      params.put("mode", mode);
    }
  }

  private List<PaymentJournalRow> rows(
      String sql, UUID practitionerId, Map<String, Object> params) {
    Query query = em.createNativeQuery(sql).setParameter("practitioner", practitionerId);
    params.forEach(query::setParameter);
    @SuppressWarnings("unchecked")
    List<Object[]> rows = query.getResultList();
    List<PaymentJournalRow> out = new ArrayList<>(rows.size());
    for (Object[] r : rows) {
      out.add(
          new PaymentJournalRow(
              (UUID) r[0],
              (UUID) r[1],
              (String) r[2],
              (String) r[3],
              (String) r[4],
              ((Number) r[5]).longValue(),
              localDate(r[6]),
              (String) r[7],
              (String) r[8],
              instant(r[9]),
              (UUID) r[10],
              Boolean.TRUE.equals(r[11])));
    }
    return out;
  }

  private static LocalDate localDate(Object value) {
    return switch (value) {
      case null -> null;
      case LocalDate d -> d;
      case Date d -> d.toLocalDate();
      default -> LocalDate.parse(value.toString());
    };
  }

  private static Instant instant(Object value) {
    return switch (value) {
      case null -> null;
      case Instant i -> i;
      case OffsetDateTime o -> o.toInstant();
      case ZonedDateTime z -> z.toInstant();
      case Timestamp t -> t.toInstant();
      default -> OffsetDateTime.parse(value.toString()).toInstant();
    };
  }
}
