package de.caritas.cob.userservice.api.service.journey;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RegistrationAnswersServiceTest {

  private static final Map<String, Object> JOURNEY =
      Map.of(
          "name",
          "U25",
          "phases",
          Map.of(
              "departure",
              List.of(
                  Map.of("id", "topic", "kind", "core", "core", "topic"),
                  Map.of(
                      "id",
                      "s1",
                      "kind",
                      "question",
                      "questions",
                      List.of(
                          Map.of(
                              "id",
                              "q1",
                              "version",
                              2,
                              "label",
                              Map.of("de", "Wie hast du von uns erfahren?", "en", "How?"),
                              "options",
                              List.of(
                                  Map.of("id", "o1", "label", Map.of("de", "Flyer", "en", "Flyer")),
                                  Map.of("id", "o2", "label", Map.of("de", "Schule")))),
                          Map.of("id", "q2", "label", Map.of("de", "Sonst noch?")))))));

  @Test
  @SuppressWarnings("unchecked")
  void freezesQuestionsAndChosenOptionsInEveryLanguage() {
    var body =
        RegistrationAnswersService.frozen(
            JOURNEY,
            Map.of(
                "s1",
                Map.of(
                    "questions",
                    Map.of(
                        "q1", Map.of("choices", List.of("o1")),
                        "q2", Map.of("text", "Nein")))),
            RegistrationAnswersService.Resolved.NONE,
            java.util.Set.of());
    var answers = (List<Map<String, Object>>) body.get("answers");
    assertThat(body).containsEntry("journeyName", "U25");
    assertThat(answers).hasSize(2);
    assertThat(answers.get(0))
        .containsEntry("questionId", "q1")
        .containsEntry("version", 2)
        .containsEntry("question", Map.of("de", "Wie hast du von uns erfahren?", "en", "How?"))
        .containsEntry("choices", List.of(Map.of("de", "Flyer", "en", "Flyer")));
    assertThat(answers.get(1)).containsEntry("text", "Nein");
  }

  @Test
  @SuppressWarnings("unchecked")
  void leavesOutWhatTheJourneyDoesNotAsk() {
    var body =
        RegistrationAnswersService.frozen(
            JOURNEY,
            Map.of(
                "s1", Map.of("questions", Map.of("q9", Map.of("text", "x"), "q1", Map.of())),
                "elsewhere", Map.of("questions", Map.of("q1", Map.of("text", "y")))),
            RegistrationAnswersService.Resolved.NONE,
            java.util.Set.of());
    assertThat((List<Object>) body.get("answers")).isEmpty();
  }

  @Test
  @SuppressWarnings("unchecked")
  void freezesTheAgeGenderAndProblemsThePlatformBlocksAsked() {
    var journey =
        Map.<String, Object>of(
            "name",
            "DigiSucht",
            "phases",
            Map.of(
                "departure",
                List.of(
                    Map.of(
                        "id", "a", "kind", "core", "core", "age", "title", Map.of("de", "Alter")),
                    Map.of("id", "g", "kind", "core", "core", "gender", "title", Map.of("de", "G")),
                    Map.of("id", "p", "kind", "core", "core", "topics", "title", Map.of("de", "P")),
                    Map.of("id", "t", "kind", "core", "core", "topic"))));
    var body =
        RegistrationAnswersService.frozen(
            journey,
            Map.of(),
            new RegistrationAnswersService.Resolved(
                "30", "FEMALE", List.of(Map.of("de", "Alkohol"), Map.of("de", "Cannabis"))),
            java.util.Set.of());
    var answers = (List<Map<String, Object>>) body.get("answers");
    assertThat(answers).hasSize(3);
    assertThat(answers.get(0))
        .containsEntry("question", Map.of("de", "Alter"))
        .containsEntry("text", "30");
    assertThat(answers.get(1))
        .containsEntry("choices", List.of(Map.of("de", "Weiblich", "en", "Female")));
    assertThat(answers.get(2))
        .containsEntry("choices", List.of(Map.of("de", "Alkohol"), Map.of("de", "Cannabis")));
  }
}
