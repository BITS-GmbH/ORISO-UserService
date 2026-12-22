package de.caritas.cob.userservice.api.service.addon;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonAudienceDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Finds the users of one tenant an add-on may address on its own schedule, e.g. everybody whose
 * first enquiry was four weeks ago (contract oriso-addon/v1, ADR-034). Called by the AddonService
 * only. Accounts that are deleted, being deleted or temporary (live chat) are never part of it.
 */
@Service
public class AddonAudienceService {

  static final int DEFAULT_LIMIT = 500;
  static final int MAX_LIMIT = 1000;

  /** Sessions without a tenant belong to tenant 1, as for the rest of the add-on context. */
  private static final Long LEGACY_TENANT = 1L;

  private static final List<SessionStatus> ACCEPTED =
      List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE, SessionStatus.IN_ARCHIVE);

  @PersistenceContext private EntityManager entityManager;

  @Transactional(readOnly = true)
  public AddonAudienceDTO find(AddonAudienceQuery query) {
    if (query.tenantId() == null || query.tenantId() <= 0) {
      throw new BadRequestException("tenantId must be a positive number");
    }
    int limit = query.limit() == null ? DEFAULT_LIMIT : query.limit();
    if (limit < 0 || limit > MAX_LIMIT) {
      throw new BadRequestException("limit must be between 0 and " + MAX_LIMIT);
    }
    var condition =
        switch (query.role() == null ? "" : query.role()) {
          case AddonContextService.ASKER -> askers(query);
          case AddonContextService.CONSULTANT -> consultants(query);
          default -> throw new BadRequestException("role must be 'asker' or 'consultant'");
        };

    long total =
        bind(condition, "SELECT COUNT(u) " + condition.from(), Long.class).getSingleResult();
    if (limit == 0) {
      return new AddonAudienceDTO(total, List.of(), null);
    }
    var page = "SELECT " + condition.id() + " " + condition.from();
    if (query.after() != null) {
      page += " AND " + condition.id() + " > :after";
      condition.parameters().put("after", query.after());
    }
    var ids =
        bind(condition, page + " ORDER BY " + condition.id(), String.class)
            .setMaxResults(limit + 1)
            .getResultList();
    boolean more = ids.size() > limit;
    var userIds = more ? List.copyOf(ids.subList(0, limit)) : List.copyOf(ids);
    return new AddonAudienceDTO(total, userIds, more ? userIds.get(limit - 1) : null);
  }

  private static Condition askers(AddonAudienceQuery query) {
    var parameters = new HashMap<String, Object>();
    var from =
        new StringBuilder("FROM User u WHERE u.deleteDate IS NULL AND u.temporaryAccount = FALSE");
    account(from, parameters, query);
    if (concernsSession(query)) {
      from.append(" AND EXISTS (SELECT s.id FROM Session s WHERE s.user = u")
          .append(" AND s.registrationType <> :anonymous AND s.deleteDate IS NULL");
      parameters.put("anonymous", RegistrationType.ANONYMOUS);
      tenant(from, "s", query);
      if (hasAgencies(query)) {
        from.append(" AND s.agencyId IN :agencyIds");
        parameters.put("agencyIds", query.agencyIds());
      }
      period(
          from,
          parameters,
          "s.enquiryMessageDate",
          "enquiry",
          query.enquiryFrom(),
          query.enquiryUntil());
      if (query.accepted() != null) {
        from.append(" AND s.status ")
            .append(query.accepted() ? "IN" : "NOT IN")
            .append(" :accepted");
        parameters.put("accepted", ACCEPTED);
      }
      from.append(")");
    }
    return new Condition("u.userId", from.toString(), parameters);
  }

  private static Condition consultants(AddonAudienceQuery query) {
    if (query.enquiryFrom() != null || query.enquiryUntil() != null || query.accepted() != null) {
      throw new BadRequestException("enquiry and accepted are criteria for advice seekers only");
    }
    var parameters = new HashMap<String, Object>();
    var from =
        new StringBuilder("FROM Consultant u WHERE u.deleteDate IS NULL AND u.status = :created");
    parameters.put("created", ConsultantStatus.CREATED);
    account(from, parameters, query);
    if (hasAgencies(query)) {
      from.append(" AND EXISTS (SELECT a.id FROM ConsultantAgency a WHERE a.consultant = u")
          .append(" AND a.deleteDate IS NULL AND a.agencyId IN :agencyIds)");
      parameters.put("agencyIds", query.agencyIds());
    }
    return new Condition("u.id", from.toString(), parameters);
  }

  /** What holds for every account: its tenant, that it is in use, and when it was registered. */
  private static void account(
      StringBuilder from, Map<String, Object> parameters, AddonAudienceQuery query) {
    tenant(from, "u", query);
    parameters.put("tenantId", query.tenantId());
    from.append(" AND (u.deletionLifecycleState IS NULL OR u.deletionLifecycleState = :active)");
    parameters.put("active", DeletionLifecycleState.ACTIVE);
    period(
        from,
        parameters,
        "u.createDate",
        "registered",
        query.registeredFrom(),
        query.registeredUntil());
  }

  private static void tenant(StringBuilder from, String alias, AddonAudienceQuery query) {
    from.append(" AND (").append(alias).append(".tenantId = :tenantId");
    if (LEGACY_TENANT.equals(query.tenantId())) {
      from.append(" OR ").append(alias).append(".tenantId IS NULL");
    }
    from.append(")");
  }

  private static void period(
      StringBuilder from,
      Map<String, Object> parameters,
      String field,
      String name,
      Instant start,
      Instant end) {
    if (start != null) {
      from.append(" AND ").append(field).append(" >= :").append(name).append("From");
      parameters.put(name + "From", utc(start));
    }
    if (end != null) {
      from.append(" AND ").append(field).append(" < :").append(name).append("Until");
      parameters.put(name + "Until", utc(end));
    }
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static boolean hasAgencies(AddonAudienceQuery query) {
    return query.agencyIds() != null && !query.agencyIds().isEmpty();
  }

  private static boolean concernsSession(AddonAudienceQuery query) {
    return hasAgencies(query)
        || query.enquiryFrom() != null
        || query.enquiryUntil() != null
        || query.accepted() != null;
  }

  private <T> TypedQuery<T> bind(Condition condition, String jpql, Class<T> type) {
    var typed = entityManager.createQuery(jpql, type);
    condition.parameters().forEach(typed::setParameter);
    return typed;
  }

  /** The built query: fixed text and parameter names only, every value is a bound parameter. */
  private record Condition(String id, String from, Map<String, Object> parameters) {}
}
