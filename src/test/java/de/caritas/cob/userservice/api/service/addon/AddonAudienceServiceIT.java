package de.caritas.cob.userservice.api.service.addon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

import com.neovisionaries.i18n.LanguageCode;
import de.caritas.cob.userservice.api.UserServiceApplication;
import de.caritas.cob.userservice.api.adapters.web.dto.AddonAudienceDTO;
import de.caritas.cob.userservice.api.exception.httpresponses.BadRequestException;
import de.caritas.cob.userservice.api.model.Consultant;
import de.caritas.cob.userservice.api.model.ConsultantAgency;
import de.caritas.cob.userservice.api.model.ConsultantStatus;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.model.Session.RegistrationType;
import de.caritas.cob.userservice.api.model.Session.SessionStatus;
import de.caritas.cob.userservice.api.model.User;
import de.caritas.cob.userservice.api.service.addon.AddonAudienceQuery.Registration;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import de.caritas.cob.userservice.api.tenant.TenantContext;
import de.caritas.cob.userservice.api.workflow.delete.model.DeletionLifecycleState;
import de.caritas.cob.userservice.topicservice.generated.web.model.TopicDTO;
import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase.Replace;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;

/** Against the database, with a tenant of its own so the seeded users do not count. */
@SpringBootTest(classes = UserServiceApplication.class)
@TestPropertySource(properties = "spring.profiles.active=testing")
@AutoConfigureTestDatabase(replace = Replace.NONE)
@Transactional
class AddonAudienceServiceIT {

  private static final Long TENANT = 9471L;
  private static final Long OTHER_TENANT = 9472L;
  private static final Instant DAY = Instant.parse("2026-11-20T00:00:00Z");
  private static final Instant NEXT_DAY = Instant.parse("2026-11-21T00:00:00Z");

  @Autowired private AddonAudienceService service;
  @Autowired private EntityManager entityManager;
  @MockitoBean private TopicService topicService;

  @Value("${identity.email-dummy-suffix}")
  private String emailDummySuffix;

  @BeforeEach
  void technicalCall() {
    TenantContext.setCurrentTenant(TenantContext.TECHNICAL_TENANT_ID);
  }

  @AfterEach
  void clear() {
    TenantContext.clear();
  }

  @Test
  void findsAskersOfTheTenantInUse() {
    asker("aud-1", user -> {});
    asker("aud-other", user -> user.setTenantId(OTHER_TENANT));
    asker("aud-deleted", user -> user.setDeleteDate(LocalDateTime.now()));
    asker("aud-guest", user -> user.setTemporaryAccount(true));
    asker("aud-read-only", user -> user.setDeletionLifecycleState(otherThanActive()));

    var found = find("asker", q -> {});

    assertThat(found.userIds()).containsExactly("aud-1");
    assertThat(found.total()).isEqualTo(1);
    assertThat(found.next()).isNull();
  }

  @Test
  void takesThePeriodOfTheEnquiryFromInclusiveUntilExclusive() {
    session(asker("aud-before"), s -> s.setEnquiryMessageDate(utc(DAY).minusSeconds(1)));
    session(asker("aud-first"), s -> s.setEnquiryMessageDate(utc(DAY)));
    session(asker("aud-last"), s -> s.setEnquiryMessageDate(utc(NEXT_DAY).minusSeconds(1)));
    session(asker("aud-after"), s -> s.setEnquiryMessageDate(utc(NEXT_DAY)));
    session(asker("aud-never"), s -> s.setEnquiryMessageDate(null));

    var found = find("asker", q -> q.enquiry(DAY, NEXT_DAY));

    assertThat(found.userIds()).containsExactly("aud-first", "aud-last");
  }

  @Test
  void wantsAgencyEnquiryAndAcceptanceInTheSameSession() {
    var match = asker("aud-match");
    session(match, s -> accepted(s, 3L, DAY));
    session(match, s -> accepted(s, 3L, DAY));
    var mixed = asker("aud-mixed");
    session(mixed, s -> accepted(s, 4L, DAY));
    session(mixed, s -> s.setAgencyId(3L));

    var found = find("asker", q -> q.enquiry(DAY, NEXT_DAY).agencies(List.of(3L)).accepted(true));

    assertThat(found.userIds()).containsExactly("aud-match");
    assertThat(found.total()).isEqualTo(1);
  }

  @Test
  void tellsAcceptedFromWaitingEnquiries() {
    session(asker("aud-new"), s -> s.setStatus(SessionStatus.NEW));
    session(asker("aud-running"), s -> s.setStatus(SessionStatus.IN_PROGRESS));
    session(asker("aud-archived"), s -> s.setStatus(SessionStatus.IN_ARCHIVE));
    session(
        asker("aud-live-chat"),
        s -> {
          s.setStatus(SessionStatus.IN_PROGRESS);
          s.setRegistrationType(RegistrationType.ANONYMOUS);
        });
    session(
        asker("aud-foreign-session"),
        s -> {
          s.setStatus(SessionStatus.IN_PROGRESS);
          s.setTenantId(OTHER_TENANT);
        });

    assertThat(find("asker", q -> q.accepted(true)).userIds())
        .containsExactly("aud-archived", "aud-running");
    assertThat(find("asker", q -> q.accepted(false)).userIds()).containsExactly("aud-new");
  }

  @Test
  void filtersByRegistration() {
    asker("aud-old", user -> user.setCreateDate(utc(DAY).minusDays(1)));
    asker("aud-that-day", user -> user.setCreateDate(utc(DAY).plusHours(5)));

    assertThat(find("asker", q -> q.registered(DAY, NEXT_DAY)).userIds())
        .containsExactly("aud-that-day");
    assertThat(find("asker", q -> q.registered(null, DAY)).userIds()).containsExactly("aud-old");
  }

  @Test
  void filtersByRegistrationData() {
    registered("aud-anna", 18, "FEMALE", "SELF_COUNSELLING", "80331");
    registered("aud-bert", 27, "male", "RELATIVE_COUNSELLING", "81000");
    registered("aud-cleo", 28, "DIVERSE", "SELF_COUNSELLING", "10115");
    registered("aud-none", null, null, null, "00000");

    assertThat(find("asker", q -> q.registration(18, 27, null, null, null, null)).userIds())
        .containsExactly("aud-anna", "aud-bert");
    assertThat(
            find(
                    "asker",
                    q -> q.registration(null, null, List.of("MALE", "diverse"), null, null, null))
                .userIds())
        .containsExactly("aud-bert", "aud-cleo");
    assertThat(
            find(
                    "asker",
                    q -> q.registration(19, null, null, List.of("SELF_COUNSELLING"), null, null))
                .userIds())
        .containsExactly("aud-cleo");
    assertThat(
            find("asker", q -> q.registration(null, null, null, null, null, List.of("8", "10115")))
                .userIds())
        .containsExactly("aud-anna", "aud-bert", "aud-cleo");
    assertThat(
            find("asker", q -> q.registration(null, null, null, null, null, List.of("0")))
                .userIds())
        .isEmpty();
    assertThat(find("asker", q -> q.registration(null, null, null, null, List.of(), null)).total())
        .isEqualTo(4);
  }

  @Test
  void findsTopicsByNameAndNobodyForAnUnknownOne() {
    session(asker("aud-alc"), s -> s.setMainTopicId(7L));
    session(asker("aud-can"), s -> s.setMainTopicId(8L));
    when(topicService.getTopicNamesForTenant(TENANT))
        .thenReturn(
            Map.of(
                7L, new TopicDTO().id(7L).name("Alkohol, Tabak"),
                8L, new TopicDTO().id(8L).name("Cannabis")));

    assertThat(topic("alkohol, tabak").userIds()).containsExactly("aud-alc");
    assertThat(topic("Unbekannt")).isEqualTo(new AddonAudienceDTO(0, List.of(), null));
    when(topicService.getTopicNamesForTenant(TENANT)).thenThrow(new IllegalStateException("down"));
    assertThatThrownBy(() -> topic("Cannabis")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void tellsWhoGaveAnEmailAddress() {
    asker("aud-given");
    asker("aud-dummy", user -> user.setEmail("aud-dummy" + emailDummySuffix.toUpperCase()));
    asker("aud-blank", user -> user.setEmail(" "));

    assertThat(find("asker", q -> q.email(true)).userIds()).containsExactly("aud-given");
    assertThat(find("asker", q -> q.email(false)).userIds())
        .containsExactly("aud-blank", "aud-dummy");
  }

  private AddonAudienceDTO topic(String name) {
    return find("asker", q -> q.registration(null, null, null, null, List.of(name), null));
  }

  private void registered(String id, Integer age, String gender, String relation, String postcode) {
    session(
        asker(id),
        s -> {
          s.setUserAge(age);
          s.setUserGender(gender);
          s.setCounsellingRelation(relation);
          s.setPostcode(postcode);
        });
  }

  @Test
  void pagesThroughAllAndCountsWithoutIds() {
    for (var id : List.of("aud-c", "aud-a", "aud-b")) {
      asker(id);
    }

    var first = find("asker", q -> q.page(null, 2));
    assertThat(first.userIds()).containsExactly("aud-a", "aud-b");
    assertThat(first.next()).isEqualTo("aud-b");
    var second = find("asker", q -> q.page(first.next(), 2));
    assertThat(second.userIds()).containsExactly("aud-c");
    assertThat(second.total()).isEqualTo(3);
    assertThat(second.next()).isNull();
    assertThat(find("asker", q -> q.page(null, 0)))
        .isEqualTo(new AddonAudienceDTO(3, List.of(), null));
  }

  @Test
  void findsConsultantsByAgencyAndRegistration() {
    var inAgency = consultant("aud-con-1", ConsultantStatus.CREATED, utc(DAY));
    agency(inAgency, 3L, null);
    agency(consultant("aud-con-left", ConsultantStatus.CREATED, utc(DAY)), 3L, utc(DAY));
    agency(consultant("aud-con-pending", ConsultantStatus.IN_PROGRESS, utc(DAY)), 3L, null);

    assertThat(find("consultant", q -> q.agencies(List.of(3L))).userIds())
        .containsExactly("aud-con-1");
    assertThat(find("consultant", q -> q.registered(null, DAY)).userIds()).isEmpty();
    assertThat(find("consultant", q -> q.registered(DAY, null)).userIds())
        .containsExactly("aud-con-1", "aud-con-left");
  }

  @Test
  void refusesWhatItCannotAnswer() {
    assertBadRequest("admin", q -> {});
    assertBadRequest(null, q -> {});
    assertBadRequest("consultant", q -> q.accepted(true));
    assertBadRequest("asker", q -> q.page(null, 1001));
    assertBadRequest("consultant", q -> q.email(true));
    assertBadRequest("consultant", q -> q.registration(18, null, null, null, null, null));
    assertBadRequest("asker", q -> q.registration(null, null, null, null, null, List.of("8%")));
    assertThatThrownBy(
            () ->
                service.find(
                    new AddonAudienceQuery(
                        0L, "asker", null, null, null, null, null, null, null, null, null, null)))
        .isInstanceOf(BadRequestException.class);
  }

  private void assertBadRequest(String role, Consumer<Criteria> criteria) {
    assertThatThrownBy(() -> find(role, criteria)).isInstanceOf(BadRequestException.class);
  }

  private AddonAudienceDTO find(String role, Consumer<Criteria> criteria) {
    entityManager.flush();
    var q = new Criteria();
    criteria.accept(q);
    return service.find(
        new AddonAudienceQuery(
            TENANT,
            role,
            q.agencyIds,
            q.registeredFrom,
            q.registeredUntil,
            q.enquiryFrom,
            q.enquiryUntil,
            q.accepted,
            q.registration,
            q.email,
            q.after,
            q.limit));
  }

  private static class Criteria {
    private List<Long> agencyIds;
    private Instant registeredFrom;
    private Instant registeredUntil;
    private Instant enquiryFrom;
    private Instant enquiryUntil;
    private Boolean accepted;
    private Registration registration;
    private Boolean email;
    private String after;
    private Integer limit;

    Criteria agencies(List<Long> ids) {
      agencyIds = ids;
      return this;
    }

    Criteria registered(Instant from, Instant until) {
      registeredFrom = from;
      registeredUntil = until;
      return this;
    }

    Criteria enquiry(Instant from, Instant until) {
      enquiryFrom = from;
      enquiryUntil = until;
      return this;
    }

    Criteria accepted(boolean value) {
      accepted = value;
      return this;
    }

    Criteria registration(
        Integer ageFrom,
        Integer ageTo,
        List<String> genders,
        List<String> relations,
        List<String> topics,
        List<String> postcodes) {
      registration = new Registration(ageFrom, ageTo, genders, relations, topics, postcodes);
      return this;
    }

    Criteria email(boolean given) {
      email = given;
      return this;
    }

    Criteria page(String from, int size) {
      after = from;
      limit = size;
      return this;
    }
  }

  private static DeletionLifecycleState otherThanActive() {
    return List.of(DeletionLifecycleState.values()).stream()
        .filter(state -> state != DeletionLifecycleState.ACTIVE)
        .findFirst()
        .orElseThrow();
  }

  private User asker(String id) {
    return asker(id, user -> {});
  }

  private User asker(String id, Consumer<User> customizer) {
    var user = new User(id, null, id, id + "@example.invalid", true);
    user.setTenantId(TENANT);
    user.setLanguageCode(LanguageCode.de);
    entityManager.persist(user);
    // After persist: JPA auditing sets the creation date itself.
    user.setCreateDate(utc(DAY));
    customizer.accept(user);
    return user;
  }

  private void session(User user, Consumer<Session> customizer) {
    var session = new Session(user, 1, "00000", 1L, SessionStatus.NEW, false);
    session.setRegistrationType(RegistrationType.REGISTERED);
    session.setLanguageCode(LanguageCode.de);
    session.setIsConsultantDirectlySet(false);
    session.setTenantId(TENANT);
    customizer.accept(session);
    entityManager.persist(session);
  }

  private static void accepted(Session session, Long agencyId, Instant enquiry) {
    session.setAgencyId(agencyId);
    session.setStatus(SessionStatus.IN_PROGRESS);
    session.setEnquiryMessageDate(utc(enquiry));
  }

  private Consultant consultant(String id, ConsultantStatus status, LocalDateTime created) {
    var consultant =
        Consultant.builder()
            .id(id)
            .matrixUserId("@" + id + ":oriso.invalid")
            .username(id)
            .firstName("Audience")
            .lastName("Test")
            .email(id + "@example.invalid")
            .encourage2fa(true)
            .magicLinkLoginEnabled(false)
            .notifyEnquiriesRepeating(true)
            .notifyNewChatMessageFromAdviceSeeker(true)
            .walkThroughEnabled(true)
            .languageCode(LanguageCode.de)
            .tenantId(TENANT)
            .status(status)
            .createDate(created)
            .updateDate(created)
            .build();
    entityManager.persist(consultant);
    return consultant;
  }

  private void agency(Consultant consultant, Long agencyId, LocalDateTime deleted) {
    entityManager.persist(
        ConsultantAgency.builder()
            .consultant(consultant)
            .agencyId(agencyId)
            .tenantId(TENANT)
            .createDate(utc(DAY))
            .updateDate(utc(DAY))
            .deleteDate(deleted)
            .build());
  }

  private static LocalDateTime utc(Instant instant) {
    return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
  }
}
