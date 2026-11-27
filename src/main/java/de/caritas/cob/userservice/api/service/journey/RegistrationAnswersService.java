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
import java.time.LocalDateTime;
import java.util.ArrayList;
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
  private static final ObjectMapper MAPPER = new ObjectMapper();
  private static final TypeReference<LinkedHashMap<String, Object>> AS_MAP =
      new TypeReference<>() {};

  private final @NonNull RegistrationAnswersRepository answers;
  private final @NonNull JourneyRecordRepository journeys;
  private final @NonNull SessionRepository sessions;
  private final @NonNull ConsultantAgencyRepository consultantAgencies;
  private final @NonNull CaseHandoverService caseHandovers;
  private final @NonNull AuthenticatedUser caller;

  /**
   * Stores the answers given in the registration of {@code sessionId}. Never fails the
   * registration: answers that cannot be matched to the journey are left out and logged.
   */
  public void keep(
      Long sessionId, String userId, String journeyId, Map<String, Object> processAnswers) {
    if (sessionId == null || journeyId == null || processAnswers == null) {
      return;
    }
    try {
      journeys
          .findById(new JourneyRecord.Key(PLATFORM, PLATFORM_SCOPE_ID, journeyId))
          .map(JourneyService::bodyOf)
          .map(journey -> frozen(journey, processAnswers))
          .filter(body -> !((List<?>) body.get("answers")).isEmpty())
          .ifPresent(
              body ->
                  answers.save(
                      new RegistrationAnswers(
                          sessionId, userId, journeyId, write(body), LocalDateTime.now())));
    } catch (RuntimeException unexpected) {
      log.warn("Registration answers of session {} not kept", sessionId, unexpected);
    }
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
  static Map<String, Object> frozen(Map<String, Object> journey, Map<String, Object> given) {
    var result = new ArrayList<Map<String, Object>>();
    var phases = (Map<String, Object>) journey.getOrDefault("phases", Map.of());
    for (var stepEntry : (List<Object>) phases.getOrDefault("departure", List.of())) {
      var step = (Map<String, Object>) stepEntry;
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
