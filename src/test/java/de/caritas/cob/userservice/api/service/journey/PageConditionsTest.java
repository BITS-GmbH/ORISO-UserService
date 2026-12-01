package de.caritas.cob.userservice.api.service.journey;

import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.mail;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.phase;
import static de.caritas.cob.userservice.api.service.journey.JourneyFixtures.step;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PageConditionsTest {

  private static Map<String, Object> page(String id, Map<String, Object> when, String... steps) {
    var page = new LinkedHashMap<String, Object>();
    page.put("id", id);
    page.put("title", Map.of());
    page.put("stepIds", List.of(steps));
    if (when != null) page.put("when", when);
    return page;
  }

  private static Map<String, Object> answerRule(String stepId, String... options) {
    return Map.of(
        "kind", "answer", "stepId", stepId, "questionId", "q1", "optionIds", List.of(options));
  }

  private static Map<String, Object> when(String match, Map<String, Object>... rules) {
    return Map.of("match", match, "rules", List.of(rules));
  }

  /** topic, a question, a page shown on a condition, then postcode, centre and consent. */
  private static Map<String, Object> branching(Map<String, Object> when) {
    var journey = mail("j1");
    var question = step("j1:q", "question", null);
    question.put("questions", List.of(Map.of("id", "q1", "options", List.of())));
    var extra = step("j1:extra", "question", null);
    var departure = phase(journey, "departure");
    departure.add(1, question);
    departure.add(2, extra);
    journey.put(
        "pages",
        new ArrayList<>(
            List.of(
                page("p1", null, "j1:topic"),
                page("p2", null, "j1:q"),
                page("p3", when, "j1:extra"),
                page("p4", null, "j1:postcode", "j1:agency"),
                page("p5", null, "j1:consent"))));
    return journey;
  }

  @Test
  void acceptsConditionsOnEarlierTopicAndAnswers() {
    var journey =
        branching(
            when("any", answerRule("j1:q", "o1"), Map.of("kind", "topic", "topicIds", List.of(1))));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesAConditionThatLooksAhead() {
    var journey = branching(when("all", answerRule("j1:extra", "o1")));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("earlier page");
  }

  @Test
  void refusesAConditionOnAPageThatMustShow() {
    var journey = branching(null);
    ((List<Map<String, Object>>) journey.get("pages"))
        .set(3, page("p4", when("all", answerRule("j1:q", "o1")), "j1:postcode", "j1:agency"));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", journey))
        .hasMessageContaining("always shown");
  }

  @Test
  void hidesThePagesWhoseConditionFails() {
    var journey = branching(when("all", answerRule("j1:q", "o2")));
    var chose =
        Map.<String, Object>of(
            "j1:q", Map.of("questions", Map.of("q1", Map.of("choices", List.of("o1")))));
    assertThat(
            PageConditions.hiddenStepIds(journey, new PageConditions.Given(1L, List.of(), chose)))
        .containsExactly("j1:extra");
    var choseIt =
        Map.<String, Object>of(
            "j1:q", Map.of("questions", Map.of("q1", Map.of("choices", List.of("o2")))));
    assertThat(
            PageConditions.hiddenStepIds(journey, new PageConditions.Given(1L, List.of(), choseIt)))
        .isEmpty();
  }

  private static Map<String, Object> agencyRule(Map<String, Object> when, List<Object> agencies) {
    return Map.of("id", "r1", "when", when, "agencyIds", agencies);
  }

  @Test
  void acceptsAgencyRulesOnWhatIsAskedBeforeTheCentre() {
    var journey = branching(null);
    journey.put(
        "agencyRules", List.of(agencyRule(when("all", answerRule("j1:q", "o1")), List.of(4))));
    assertThatCode(() -> JourneyRules.checkJourney("j1", journey)).doesNotThrowAnyException();
  }

  @Test
  void refusesAgencyRulesWithoutCentresOrReadingLater() {
    var noCentres = branching(null);
    noCentres.put(
        "agencyRules", List.of(agencyRule(when("all", answerRule("j1:q", "o1")), List.of())));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", noCentres))
        .hasMessageContaining("centres");

    var later = branching(null);
    var departure = phase(later, "departure");
    var question = departure.remove(1);
    departure.add(departure.size() - 1, question);
    later.put(
        "agencyRules", List.of(agencyRule(when("all", answerRule("j1:q", "o1")), List.of(4))));
    assertThatThrownBy(() -> JourneyRules.checkJourney("j1", later))
        .hasMessageContaining("earlier page");
  }
}
