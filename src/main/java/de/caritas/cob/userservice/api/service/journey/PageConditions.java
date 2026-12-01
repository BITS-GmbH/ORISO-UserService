package de.caritas.cob.userservice.api.service.journey;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * When a page of a registration process is shown (ADR-040): {@code when} holds all or any of its
 * rules, each reading the main topic, the ticked topics or the answer to a question on an earlier
 * page. The Admin keeps the same rules; the server checks them on save and applies them to the
 * answers it keeps.
 */
public final class PageConditions {

  private static final Set<String> MATCHES = Set.of("all", "any");

  /** Blocks a hidden page would leave the registration without. */
  private static final Set<String> ALWAYS_SHOWN =
      Set.of("topic", "postcode", "agency", "agencyList", "username", "consent", "email");

  /** What the person gave that the rules read. */
  public record Given(
      Long mainTopicId, Collection<Long> topicIds, Map<String, Object> processAnswers) {}

  private PageConditions() {}

  /** Refuses a condition that is malformed, sits on a page that must show or looks ahead. */
  @SuppressWarnings("unchecked")
  static void check(Map<String, Object> journey) {
    checkAgencyRules(journey);
    if (!(journey.get("pages") instanceof List<?> pages)) {
      return;
    }
    var coreOf = coresById(journey);
    var questionsOf = questionsById(journey);
    var earlier = new HashSet<String>();
    for (var entry : pages) {
      if (!(entry instanceof Map<?, ?> page)) {
        throw new IllegalArgumentException("page invalid");
      }
      var stepIds = stepIdsOf((Map<String, Object>) page);
      if (page.get("when") != null) {
        require(page.get("when") instanceof Map<?, ?>, "page condition invalid");
        var when = (Map<String, Object>) page.get("when");
        require(MATCHES.contains(when.get("match")), "page condition must match all or any");
        require(when.get("rules") instanceof List<?>, "page condition needs rules");
        require(
            stepIds.stream()
                .map(coreOf::get)
                .noneMatch(core -> core != null && ALWAYS_SHOWN.contains(core)),
            "a page with topic, postcode, centre or account is always shown");
        for (var rule : (List<Object>) when.get("rules")) {
          checkRule(rule, earlier, coreOf, questionsOf);
        }
      }
      earlier.addAll(stepIds);
    }
  }

  /**
   * Routing rules narrow the centres by answers: each reads only what is asked before the centre is
   * chosen, and names the centres it allows.
   */
  @SuppressWarnings("unchecked")
  private static void checkAgencyRules(Map<String, Object> journey) {
    var value = journey.get("agencyRules");
    if (value == null) {
      return;
    }
    require(value instanceof List<?>, "agency rules invalid");
    var coreOf = coresById(journey);
    var questionsOf = questionsById(journey);
    var beforeAgency = new HashSet<String>();
    for (var step : departure(journey)) {
      if ("agency".equals(step.get("core")) || "agencyList".equals(step.get("core"))) {
        break;
      }
      if (step.get("id") instanceof String id) {
        beforeAgency.add(id);
      }
    }
    var ids = new HashSet<String>();
    for (var entry : (List<Object>) value) {
      require(entry instanceof Map<?, ?>, "agency rule invalid");
      var rule = (Map<String, Object>) entry;
      require(
          rule.get("id") instanceof String id
              && JourneyRules.ID.matcher(id).matches()
              && ids.add(id),
          "agency rule id invalid");
      require(
          rule.get("agencyIds") instanceof List<?> agencies
              && !agencies.isEmpty()
              && agencies.stream().allMatch(Number.class::isInstance),
          "agency rule needs centres");
      require(rule.get("when") instanceof Map<?, ?>, "agency rule needs a condition");
      var when = (Map<String, Object>) rule.get("when");
      require(MATCHES.contains(when.get("match")), "agency rule must match all or any");
      require(
          when.get("rules") instanceof List<?> rules && !rules.isEmpty(),
          "agency rule needs rules");
      for (var condition : (List<Object>) when.get("rules")) {
        checkRule(condition, beforeAgency, coreOf, questionsOf);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static void checkRule(
      Object value,
      Set<String> earlier,
      Map<String, String> coreOf,
      Map<String, Set<String>> questionsOf) {
    require(value instanceof Map<?, ?>, "page condition rule invalid");
    var rule = (Map<String, Object>) value;
    var kind = rule.get("kind");
    if ("topic".equals(kind) || "topics".equals(kind)) {
      require(
          rule.get("topicIds") instanceof List<?> ids
              && ids.stream().allMatch(Number.class::isInstance),
          "page condition topics invalid");
      require(
          earlier.stream().anyMatch(id -> kind.equals(coreOf.get(id))),
          "a page condition reads only what an earlier page asks");
      return;
    }
    require("answer".equals(kind), "unknown page condition");
    var stepId = rule.get("stepId");
    require(
        stepId instanceof String id && earlier.contains(id),
        "a page condition reads only what an earlier page asks");
    require(
        questionsOf.getOrDefault(stepId, Set.of()).contains(rule.get("questionId")),
        "page condition question unknown");
    require(rule.get("optionIds") instanceof List<?>, "page condition options invalid");
  }

  /** The check-in steps on pages whose condition does not hold for what the person gave. */
  @SuppressWarnings("unchecked")
  public static Set<String> hiddenStepIds(Map<String, Object> journey, Given given) {
    var hidden = new HashSet<String>();
    if (!(journey.get("pages") instanceof List<?> pages)) {
      return hidden;
    }
    for (var entry : pages) {
      if (entry instanceof Map<?, ?> page
          && page.get("when") instanceof Map<?, ?> when
          && !holds((Map<String, Object>) when, given)) {
        hidden.addAll(stepIdsOf((Map<String, Object>) page));
      }
    }
    return hidden;
  }

  @SuppressWarnings("unchecked")
  private static boolean holds(Map<String, Object> when, Given given) {
    if (!(when.get("rules") instanceof List<?> rules) || rules.isEmpty()) {
      return true;
    }
    var results = rules.stream().map(rule -> ruleHolds((Map<String, Object>) rule, given)).toList();
    return "any".equals(when.get("match"))
        ? results.contains(true)
        : results.stream().allMatch(Boolean::booleanValue);
  }

  @SuppressWarnings("unchecked")
  private static boolean ruleHolds(Map<String, Object> rule, Given given) {
    var kind = rule.get("kind");
    if ("topic".equals(kind)) {
      return given.mainTopicId() != null
          && longs(rule.get("topicIds")).contains(given.mainTopicId());
    }
    if ("topics".equals(kind)) {
      var wanted = longs(rule.get("topicIds"));
      return given.topicIds() != null && given.topicIds().stream().anyMatch(wanted::contains);
    }
    if (given.processAnswers() == null
        || !(given.processAnswers().get(rule.get("stepId")) instanceof Map<?, ?> step)
        || !(step.get("questions") instanceof Map<?, ?> questions)
        || !(questions.get(rule.get("questionId")) instanceof Map<?, ?> answer)
        || !(answer.get("choices") instanceof List<?> choices)
        || !(rule.get("optionIds") instanceof List<?> options)) {
      return false;
    }
    return choices.stream().anyMatch(options::contains);
  }

  private static Set<Long> longs(Object value) {
    var result = new HashSet<Long>();
    if (value instanceof List<?> list) {
      list.forEach(
          item -> {
            if (item instanceof Number number) {
              result.add(number.longValue());
            }
          });
    }
    return result;
  }

  private static List<String> stepIdsOf(Map<String, Object> page) {
    return page.get("stepIds") instanceof List<?> ids
        ? ids.stream().filter(String.class::isInstance).map(String.class::cast).toList()
        : List.of();
  }

  @SuppressWarnings("unchecked")
  private static List<Map<String, Object>> departure(Map<String, Object> journey) {
    return journey.get("phases") instanceof Map<?, ?> phases
            && phases.get("departure") instanceof List<?> steps
        ? steps.stream()
            .filter(Map.class::isInstance)
            .map(step -> (Map<String, Object>) step)
            .toList()
        : List.of();
  }

  private static Map<String, String> coresById(Map<String, Object> journey) {
    var result = new java.util.HashMap<String, String>();
    departure(journey)
        .forEach(
            step -> {
              if (step.get("id") instanceof String id && step.get("core") instanceof String core) {
                result.put(id, core);
              }
            });
    return result;
  }

  private static Map<String, Set<String>> questionsById(Map<String, Object> journey) {
    var result = new java.util.HashMap<String, Set<String>>();
    departure(journey)
        .forEach(
            step -> {
              if (step.get("id") instanceof String id
                  && step.get("questions") instanceof List<?> questions) {
                var ids = new HashSet<String>();
                questions.forEach(
                    question -> {
                      if (question instanceof Map<?, ?> map) {
                        ids.add(Objects.toString(map.get("id"), null));
                      }
                    });
                result.put(id, ids);
              }
            });
    return result;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalArgumentException(message);
    }
  }
}
