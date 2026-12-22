package de.caritas.cob.userservice.api.service.addon;

import de.caritas.cob.userservice.api.adapters.web.dto.AddonAudienceDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Registration;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.TypedQuery;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Finds the users of one tenant an add-on may address on its own schedule, e.g. everybody whose
 * first enquiry was four weeks ago (contract oriso-addon/v1, ADR-034). Called by the AddonService
 * only. Accounts that are deleted, being deleted or temporary (live chat) are never part of it.
 */
@Service
@RequiredArgsConstructor
public class AddonAudienceService {

  static final int DEFAULT_LIMIT = 500;
  static final int MAX_LIMIT = 1000;

  /** Sessions without a tenant belong to tenant 1, as for the rest of the add-on context. */
  private static final Long LEGACY_TENANT = 1L;

  private static final List<SessionStatus> ACCEPTED =
      List.of(SessionStatus.IN_PROGRESS, SessionStatus.DONE, SessionStatus.IN_ARCHIVE);

  /** What a session without a postcode holds. */
  private static final String DUMMY_POSTCODE = "00000";

  private static final Pattern POSTCODE = Pattern.compile("\\d{1,5}");

  private final @NonNull TopicService topicService;

  @Value("${identity.email-dummy-suffix:}")
  private String emailDummySuffix;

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

  private Condition askers(AddonAudienceQuery query) {
    var parameters = new HashMap<String, Object>();
    var from =
        new StringBuilder("FROM User u WHERE u.deleteDate IS NULL AND u.temporaryAccount = FALSE");
    account(from, parameters, query);
    if (query.email() != null) {
      email(from, parameters, query.email());
    }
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
      if (query.registration() != null) {
        registration(from, parameters, query.registration(), query.tenantId());
      }
      from.append(")");
    }
    return new Condition("u.userId", from.toString(), parameters);
  }

  private static Condition consultants(AddonAudienceQuery query) {
    if (query.enquiryFrom() != null
        || query.enquiryUntil() != null
        || query.accepted() != null
        || query.email() != null
        || hasRegistration(query)) {
      throw new BadRequestException("only agencies and registration dates apply to consultants");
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

  private void registration(
      StringBuilder from, Map<String, Object> parameters, Registration wanted, Long tenantId) {
    if (wanted.ageFrom() != null) {
      from.append(" AND s.userAge >= :ageFrom");
      parameters.put("ageFrom", wanted.ageFrom());
    }
    if (wanted.ageTo() != null) {
      from.append(" AND s.userAge <= :ageTo");
      parameters.put("ageTo", wanted.ageTo());
    }
    oneOf(from, parameters, "s.userGender", "genders", wanted.genders());
    oneOf(from, parameters, "s.counsellingRelation", "relations", wanted.relations());
    if (!Registration.isEmpty(wanted.topics())) {
      // Without the names the query fails: an answer for all topics would be too wide.
      var names = lowerCase(wanted.topics());
      var topicIds =
          topicService.getTopicNamesForTenant(tenantId).entrySet().stream()
              .filter(topic -> topic.getValue() != null && topic.getValue().getName() != null)
              .filter(topic -> names.contains(lowerCase(topic.getValue().getName())))
              .map(Map.Entry::getKey)
              .toList();
      if (topicIds.isEmpty()) {
        from.append(" AND 1 = 0");
      } else {
        from.append(" AND s.mainTopicId IN :topicIds");
        parameters.put("topicIds", topicIds);
      }
    }
    if (!Registration.isEmpty(wanted.postcodes())) {
      from.append(" AND s.postcode <> :dummyPostcode AND (");
      parameters.put("dummyPostcode", DUMMY_POSTCODE);
      for (int i = 0; i < wanted.postcodes().size(); i++) {
        var prefix = wanted.postcodes().get(i);
        if (!POSTCODE.matcher(prefix).matches()) {
          throw new BadRequestException("postcode must be one to five digits");
        }
        from.append(i == 0 ? "" : " OR ").append("s.postcode LIKE :postcode").append(i);
        parameters.put("postcode" + i, prefix + "%");
      }
      from.append(")");
    }
  }

  private static void oneOf(
      StringBuilder from,
      Map<String, Object> parameters,
      String field,
      String name,
      List<String> values) {
    if (!Registration.isEmpty(values)) {
      from.append(" AND LOWER(").append(field).append(") IN :").append(name);
      parameters.put(name, lowerCase(values));
    }
  }

  /** Accounts without an address hold none or a made-up one with the dummy suffix. */
  private void email(StringBuilder from, Map<String, Object> parameters, boolean given) {
    from.append(given ? " AND " : " AND NOT ").append("(TRIM(u.email) <> ''");
    if (emailDummySuffix != null && !emailDummySuffix.isBlank()) {
      from.append(" AND LOWER(TRIM(u.email)) NOT LIKE :dummyEmail ESCAPE '!'");
      parameters.put("dummyEmail", "%" + lowerCase(emailDummySuffix).replaceAll("([!%_])", "!$1"));
    }
    from.append(")");
  }

  private static String lowerCase(String value) {
    return value.strip().toLowerCase(Locale.ROOT);
  }

  private static List<String> lowerCase(List<String> values) {
    return values.stream().map(AddonAudienceService::lowerCase).toList();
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
        || query.accepted() != null
        || hasRegistration(query);
  }

  private static boolean hasRegistration(AddonAudienceQuery query) {
    return query.registration() != null && !query.registration().isEmpty();
  }

  private <T> TypedQuery<T> bind(Condition condition, String jpql, Class<T> type) {
    var typed = entityManager.createQuery(jpql, type);
    condition.parameters().forEach(typed::setParameter);
    return typed;
  }

  /** The built query: fixed text and parameter names only, every value is a bound parameter. */
  private record Condition(String id, String from, Map<String, Object> parameters) {}
}
