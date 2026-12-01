package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM;
import static de.caritas.cob.userservice.api.model.JourneyRecord.PLATFORM_SCOPE_ID;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.caritas.cob.userservice.api.exception.httpresponses.ForbiddenException;
import de.caritas.cob.userservice.api.exception.httpresponses.NotFoundException;
import de.caritas.cob.userservice.api.helper.AuthenticatedUser;
import de.caritas.cob.userservice.api.model.JourneyRecord;
import de.caritas.cob.userservice.api.model.RegistrationAnswers;
import de.caritas.cob.userservice.api.model.Session;
import de.caritas.cob.userservice.api.port.out.ConsultantAgencyRepository;
import de.caritas.cob.userservice.api.port.out.JourneyRecordRepository;
import de.caritas.cob.userservice.api.port.out.RegistrationAnswersRepository;
import de.caritas.cob.userservice.api.port.out.SessionRepository;
import de.caritas.cob.userservice.api.service.CaseHandoverService;
import de.caritas.cob.userservice.api.service.consultingtype.TopicService;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import lombok.NonNull;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Keeps what a person answered in a registration process (ADR-039) and shows it to the counsellors
 * of the conversation. The questions are read from the stored journey, not from the request, and
 * frozen with every language they had: a later edit never changes what was answered.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RegistrationAnswersService {

  static final String OTHER_OPTION = "__other";

  /** The languages the public topic service names topics in. */
  private static final List<String> TOPIC_LANGUAGES = List.of("de", "en");

  /** The fixed choices of the gender block, in the words the person read. */
  static final Map<String, Map<String, String>> GENDERS =
      Map.of(
          "MALE", Map.of("de", "Männlich", "en", "Male"),
          "FEMALE", Map.of("de", "Weiblich", "en", "Female"),
          "DIVERS", Map.of("de", "Divers", "en", "Diverse"),
          "NOT_PROVIDED", Map.of("de", "Keine Angabe", "en", "Not specified"));

  /**
   * What the platform blocks of a process asked (age, gender, the problems ticked), taken from the
   * registration as the session stores it. {@code postcodeFromCentre} says the session's postcode
   * is the chosen centre's, not one the person gave, so statistics can leave it out.
   */
  public record PlatformAnswers(
      String age,
      String gender,
      Long mainTopicId,
      Collection<Long> topicIds,
      boolean postcodeFromCentre) {}

  record Resolved(String age, String gender, List<Map<String, String>> topics) {

    static final Resolved NONE = new Resolved(null, null, List.of());
  }

  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<LinkedHashMap<String, Object>> AS_MAP =
      new TypeReference<>() {};

  private final @NonNull RegistrationAnswersRepository answers;
  private final @NonNull JourneyRecordRepository journeys;
  private final @NonNull SessionRepository sessions;
  private final @NonNull ConsultantAgencyRepository consultantAgencies;
  private final @NonNull CaseHandoverService caseHandovers;
  private final @NonNull AuthenticatedUser caller;
  private final @NonNull TopicService topics;

  /**
   * Stores the answers given in the registration of {@code sessionId}. Never fails the
   * registration: answers that cannot be matched to the journey are left out and logged.
   */
  public void keep(
      Long sessionId,
      String userId,
      String journeyId,
      Map<String, Object> processAnswers,
      PlatformAnswers platform) {
    if (sessionId == null || journeyId == null) {
      return;
    }
    try {
      journeys
          .findById(new JourneyRecord.Key(PLATFORM, PLATFORM_SCOPE_ID, journeyId))
          .map(JourneyService::bodyOf)
          .map(
              journey -> {
                var given = processAnswers == null ? Map.<String, Object>of() : processAnswers;
                var hidden =
                    PageConditions.hiddenStepIds(
                        journey,
                        new PageConditions.Given(
                            platform == null ? null : platform.mainTopicId(),
                            platform == null ? null : platform.topicIds(),
                            given));
                var body = frozen(journey, given, resolved(platform), hidden);
                if (platform != null && platform.postcodeFromCentre()) {
                  body.put("postcodeFromCentre", true);
                }
                return body;
              })
          .filter(
              body ->
                  !((List<?>) body.get("answers")).isEmpty()
                      || body.containsKey("postcodeFromCentre"))
          .ifPresent(
              body ->
                  answers.save(
                      new RegistrationAnswers(
                          sessionId, userId, journeyId, write(body), LocalDateTime.now())));
    } catch (RuntimeException unexpected) {
      log.warn("Registration answers of session {} not kept", sessionId, unexpected);
    }
  }

  /** Topic names in every language the public topic service gives them in. */
  private Resolved resolved(PlatformAnswers platform) {
    if (platform == null) {
      return Resolved.NONE;
    }
    var ids = platform.topicIds() == null ? List.<Long>of() : List.copyOf(platform.topicIds());
    var names = new LinkedHashMap<Long, Map<String, String>>();
    ids.forEach(id -> names.put(id, new LinkedHashMap<>()));
    if (!ids.isEmpty()) {
      for (var language : TOPIC_LANGUAGES) {
        try {
          topics
              .getActiveTopicsIn(language)
              .forEach(
                  topic -> {
                    var name = names.get(topic.getId());
                    if (name != null && topic.getName() != null) {
                      name.put(language, topic.getName().trim());
                    }
                  });
        } catch (RuntimeException unavailable) {
          log.warn("Topic names in {} for registration answers unavailable", language, unavailable);
        }
      }
    }
    var labelled =
        names.entrySet().stream()
            .map(
                entry ->
                    entry.getValue().isEmpty()
                        ? Map.of("de", "#" + entry.getKey())
                        : Map.copyOf(entry.getValue()))
            .toList();
    return new Resolved(platform.age(), platform.gender(), labelled);
  }

  /** The answers of a conversation, for a counsellor who may see it. */
  public Optional<Map<String, Object>> forSession(Long sessionId) {
    var session =
        sessions
            .findById(sessionId)
            .orElseThrow(() -> new NotFoundException("Session %s not found", sessionId));
    if (!maySee(session)) {
      throw new ForbiddenException("Only the counsellors of the conversation see its answers.");
    }
    return answers.findById(sessionId).map(row -> read(row.getBody()));
  }

  private boolean maySee(Session session) {
    if (!caller.isConsultant()) {
      return false;
    }
    var counsellor = session.getConsultant();
    if (counsellor != null) {
      return Objects.equals(counsellor.getId(), caller.getUserId())
          || caseHandovers.hasActiveCoAccess(session.getId(), caller.getUserId());
    }
    return session.getAgencyId() != null
        && consultantAgencies.existsByConsultantIdAndAgencyIdAndDeleteDateIsNull(
            caller.getUserId(), session.getAgencyId());
  }

  @SuppressWarnings("unchecked")
  static Map<String, Object> frozen(
      Map<String, Object> journey,
      Map<String, Object> given,
      Resolved platform,
      java.util.Set<String> hidden) {
    var result = new ArrayList<Map<String, Object>>();
    var phases = (Map<String, Object>) journey.getOrDefault("phases", Map.of());
    for (var stepEntry : (List<Object>) phases.getOrDefault("departure", List.of())) {
      var step = (Map<String, Object>) stepEntry;
      if (hidden.contains(step.get("id"))) {
        continue;
      }
      platformAnswerOf(step, platform).ifPresent(result::add);
      if (!(given.get(step.get("id")) instanceof Map<?, ?> stepAnswers)
          || !(stepAnswers.get("questions") instanceof Map<?, ?> byQuestion)) {
        continue;
      }
      for (var questionEntry : (List<Object>) step.getOrDefault("questions", List.of())) {
        var question = (Map<String, Object>) questionEntry;
        if (byQuestion.get(question.get("id")) instanceof Map<?, ?> answer) {
          answerOf(question, (Map<String, Object>) answer).ifPresent(result::add);
        }
      }
    }
    var body = new LinkedHashMap<String, Object>();
    body.put("journeyName", journey.getOrDefault("name", ""));
    body.put("answers", result);
    return body;
  }

  private static Optional<Map<String, Object>> platformAnswerOf(
      Map<String, Object> step, Resolved platform) {
    var core = step.get("core");
    List<Object> chosen = new ArrayList<>();
    String text = null;
    if ("age".equals(core) && platform.age() != null && !platform.age().isBlank()) {
      text = platform.age();
    } else if ("gender".equals(core) && GENDERS.containsKey(platform.gender())) {
      chosen.add(GENDERS.get(platform.gender()));
    } else if ("topics".equals(core) && platform.topics() != null) {
      chosen.addAll(platform.topics());
    }
    if (chosen.isEmpty() && text == null) {
      return Optional.empty();
    }
    var frozen = new LinkedHashMap<String, Object>();
    frozen.put("questionId", step.get("id"));
    frozen.put("version", 1);
    frozen.put("question", step.get("title"));
    frozen.put("choices", chosen);
    if (text != null) {
      frozen.put("text", text);
    }
    return Optional.of(frozen);
  }

  @SuppressWarnings("unchecked")
  private static Optional<Map<String, Object>> answerOf(
      Map<String, Object> question, Map<String, Object> answer) {
    var text = answer.get("text") instanceof String value && !value.isBlank() ? value : null;
    var chosen = new ArrayList<Object>();
    if (answer.get("choices") instanceof List<?> choices) {
      var options = (List<Object>) question.getOrDefault("options", List.of());
      for (var choice : choices) {
        options.stream()
            .map(option -> (Map<String, Object>) option)
            .filter(option -> Objects.equals(option.get("id"), choice))
            .findFirst()
            .ifPresent(option -> chosen.add(option.get("label")));
      }
    }
    if (chosen.isEmpty() && text == null) {
      return Optional.empty();
    }
    var frozen = new LinkedHashMap<String, Object>();
    frozen.put("questionId", question.get("id"));
    frozen.put("version", question.getOrDefault("version", 1));
    frozen.put("question", question.get("label"));
    frozen.put("choices", chosen);
    if (text != null) {
      frozen.put("text", text);
    }
    return Optional.of(frozen);
  }

  private static String write(Map<String, Object> body) {
    try {
      return MAPPER.writeValueAsString(body);
    } catch (Exception unwritable) {
      throw new IllegalStateException("Registration answers not writable", unwritable);
    }
  }

  private static Map<String, Object> read(String body) {
    try {
      return MAPPER.readValue(body, AS_MAP);
    } catch (Exception unreadable) {
      throw new IllegalStateException("Registration answers not readable", unreadable);
    }
  }
}
