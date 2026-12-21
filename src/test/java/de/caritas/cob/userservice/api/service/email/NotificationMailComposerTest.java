package de.caritas.cob.userservice.api.service.email;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.caritas.cob.userservice.api.service.email.layout.EmailBranding;
import de.caritas.cob.userservice.api.service.email.layout.EmailBrandingResolver;
import de.caritas.cob.userservice.mailservice.generated.web.model.Dialect;
import de.caritas.cob.userservice.mailservice.generated.web.model.LanguageCode;
import de.caritas.cob.userservice.mailservice.generated.web.model.MailDTO;
import de.caritas.cob.userservice.mailservice.generated.web.model.TemplateDataDTO;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class NotificationMailComposerTest {
  private final EmailBrandingResolver brandingResolver = mock(EmailBrandingResolver.class);
  private final TenantEmailBrandValues brandValues = mock(TenantEmailBrandValues.class);
  private NotificationMailComposer composer;

  @BeforeEach
  void setUp() {
    composer =
        new NotificationMailComposer(new OrisoEmailRenderer(true), brandingResolver, brandValues);
    brand(7L, "Träger Sieben");
    brand(8L, "Träger Acht");
  }

  @ParameterizedTest
  @CsvSource({
    "enquiry-notification-consultant,neue-anfrage,Neue Anfrage in Ihrer Beratungsstelle",
    "direct-enquiry-notification-consultant,direkte-anfrage,Eine Anfrage richtet sich direkt an Sie",
    "assign-enquiry-notification,anfrage-zugewiesen,Neue Beratungsanfrage",
    "daily-enquiry-notification,tagesuebersicht,Ihre Tagesübersicht"
  })
  void composesTheFourExistingOccasionsWithCompleteFactsAndBothMimeParts(
      String legacyTemplate, String designTemplate, String expectedSubject) {
    var result = composer.compose(mail(legacyTemplate), 7L);

    assertThat(result.subject()).isEqualTo(expectedSubject);
    assertThat(result.html())
        .contains("Träger Sieben", "https://tenant.example.org/sessions/consultant/");
    assertThat(result.text())
        .contains("Träger Sieben", "https://tenant.example.org/sessions/consultant/");
    assertThat(result.html()).doesNotContain("{{", ">—<");
    assertThat(result.text()).doesNotContain("{{", "—");
    assertThat(result.html())
        .contains("https://tenant.example.org/profile/einstellungen/email?mail=" + designTemplate);
    assertThat(result.text())
        .contains("https://tenant.example.org/profile/einstellungen/email?mail=" + designTemplate);
  }

  @ParameterizedTest
  @CsvSource({
    "DE,FORMAL,Neue Nachricht auf Independent Platform,Bitte melden Sie sich an.",
    "DE,INFORMAL,Neue Nachricht auf Independent Platform,Bitte melde dich an.",
    "EN,FORMAL,New message on Independent Platform,Please sign in.",
    "FR,FORMAL,Nouveau message sur Independent Platform,Veuillez vous connecter.",
    "RU,FORMAL,Новое сообщение на Independent Platform,'Пожалуйста, войдите в систему.'",
    "TI,FORMAL,ሓድሽ መልእኽቲ ኣብ Independent Platform,በጃኹም እተዉ።",
    "TR,FORMAL,Independent Platform üzerinde yeni mesaj,Lütfen giriş yapın."
  })
  void automaticInquiryAcceptedRendersNeutralSubjectAndBothMimePartsInEveryVariant(
      LanguageCode language, Dialect dialect, String subject, String prompt) throws Exception {
    var mail = mail("inquiry-accepted-notification").language(language).dialect(dialect);
    mail.addTemplateDataItem(new TemplateDataDTO().key("subject").value("PrivateTopic"));
    mail.addTemplateDataItem(new TemplateDataDTO().key("text").value("CounsellorName"));
    mail.addTemplateDataItem(new TemplateDataDTO().key("messageBody").value("ConfidentialCase"));

    var result = composer.compose(mail, 7L);
    assertThat(result.subject()).isEqualTo(subject).doesNotContain("Träger Sieben");
    var mime = OrisoEmailMime.alternative(result);
    assertThat(mime.getContentType()).contains("multipart/alternative");
    assertThat(mime.getCount()).isEqualTo(2);
    for (int index = 0; index < mime.getCount(); index++) {
      assertThat(mime.getBodyPart(index).getContent().toString())
          .contains("https://tenant.example.org", "Independent Platform")
          .doesNotContain("PrivateTopic", "CounsellorName", "ConfidentialCase", "Housing", "{{");
    }
    assertThat(result.html()).contains(prompt);
    assertThat(result.text()).contains(prompt);
  }

  @Test
  void addonNotificationUsesTheNeutralNoticeAndNeverItsInputText() {
    var mail = mail("addon-notification");
    mail.addTemplateDataItem(new TemplateDataDTO().key("title").value("AddonTitle"));
    mail.addTemplateDataItem(new TemplateDataDTO().key("text").value("AddonText"));

    var result = composer.compose(mail, 7L);

    assertThat(result.subject()).isEqualTo("Neue Nachricht auf Independent Platform");
    assertThat(result.html())
        .contains("Bitte melden Sie sich an.", "https://tenant.example.org")
        .doesNotContain("AddonTitle", "AddonText", "{{");
    assertThat(result.text()).doesNotContain("AddonTitle", "AddonText", "{{");
  }

  @Test
  void addonMessageCarriesTheAddonsTextEscapedWithItsButtonIntoTheApp() throws Exception {
    var result =
        composer.compose(addonMessage("Hallo lena & Co,\n\nbitte <nehmen> Sie teil.\nDanke"), 7L);

    assertThat(result.subject()).isEqualTo("Feedback zur Beratung");
    assertThat(result.html())
        .contains(
            "<p>Hallo lena &amp; Co,</p><p>bitte &lt;nehmen&gt; Sie teil.<br>Danke</p>",
            "Zur Befragung",
            "href=\"https://tenant.example.org/addons/befragungen/umfragen?addonParams=id%3D7\"",
            "https://tenant.example.org/profile/einstellungen/email?mail=addon-nachricht",
            "kopieren Sie diesen Link in Ihren Browser:")
        .doesNotContain("<nehmen>", "{{");
    assertThat(result.text())
        .contains(
            "Hallo lena & Co,\n\nbitte <nehmen> Sie teil.\nDanke",
            "Zur Befragung:\nhttps://tenant.example.org/addons/befragungen/umfragen?addonParams=id%3D7",
            "https://tenant.example.org/profile/einstellungen/email?mail=addon-nachricht")
        .doesNotContain("{{");
    var mime = OrisoEmailMime.alternative(result);
    assertThat(mime.getCount()).isEqualTo(2);
  }

  @Test
  void addonMessageShowsHttpsAddressesAsLinksThatNameWhereTheyLead() {
    var result =
        composer.compose(addonMessage("Mehr unter https://example.org/info?a=1&b=2. Danke"), 7L);

    assertThat(result.html())
        .contains(
            "Mehr unter <a href=\"https://example.org/info?a=1&amp;b=2\" target=\"_blank\"",
            ">https://example.org/info?a=1&amp;b=2</a>. Danke");
    assertThat(result.text()).contains("Mehr unter https://example.org/info?a=1&b=2. Danke");
  }

  @Test
  void addonMessageButtonMayLeadToTheAddonsOwnAddress() {
    var mail = addonMessage("Text");
    mail.getTemplateData().removeIf(item -> "actionPath".equals(item.getKey()));
    mail.addTemplateDataItem(
        new TemplateDataDTO().key("actionUrl").value("https://umfrage.example.org/s/17"));

    var result = composer.compose(mail, 7L);

    assertThat(result.html()).contains("href=\"https://umfrage.example.org/s/17\"");
    assertThat(result.text()).contains("Zur Befragung:\nhttps://umfrage.example.org/s/17");
  }

  @Test
  void addonMessageButtonAddressMustBePlainHttps() {
    for (var url : List.of("http://example.org", "javascript:alert(1)", "https://u@evil.example")) {
      var mail = addonMessage("Text");
      mail.getTemplateData().removeIf(item -> "actionPath".equals(item.getKey()));
      mail.addTemplateDataItem(new TemplateDataDTO().key("actionUrl").value(url));
      assertThatThrownBy(() -> composer.compose(mail, 7L))
          .as(url)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("actionUrl");
    }
  }

  @Test
  void addonMessageRendersInEveryInstalledLanguage() {
    for (var language :
        List.of(
            LanguageCode.EN, LanguageCode.FR, LanguageCode.RU, LanguageCode.TI, LanguageCode.TR)) {
      var result = composer.compose(addonMessage("Text").language(language), 7L);
      assertThat(result.html())
          .contains("<html lang=\"" + language.getValue().toLowerCase() + "\">", "Text")
          .doesNotContain("{{");
      assertThat(result.subject()).isEqualTo("Feedback zur Beratung");
    }
  }

  @Test
  void addonMessageButtonNeverLeavesTheTenantsHost() {
    for (var path :
        List.of("//evil.example", "/\\evil.example", "https://evil.example", "", "/a b")) {
      var mail = addonMessage("Text");
      mail.getTemplateData().removeIf(item -> "actionPath".equals(item.getKey()));
      mail.addTemplateDataItem(new TemplateDataDTO().key("actionPath").value(path));
      assertThatThrownBy(() -> composer.compose(mail, 7L))
          .as(path)
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("actionPath");
    }
  }

  @Test
  void addonMessageRefusesAPlaceholderThatSlippedIntoTheText() {
    assertThatThrownBy(() -> composer.compose(addonMessage("Hallo {{loginUrl}}"), 7L))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("incomplete");
  }

  @Test
  void addonMessageShortensALongTextForThePreheader() {
    var result = composer.compose(addonMessage("Wort ".repeat(60)), 7L);

    assertThat(result.html()).contains("Wort Wort").contains("…");
  }

  @Test
  void automaticNoticeRejectsMissingCanonicalPlatformName() {
    var branding = new EmailBranding("Träger Sieben", null, "#1c4f8f", null, null);
    when(brandValues.values(branding, 7L)).thenReturn(Map.of("platformName", "Träger Sieben"));
    assertThatThrownBy(() -> composer.compose(mail("inquiry-accepted-notification"), 7L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("EMAIL_BRANDING_NAME");
  }

  @Test
  void usesTheExplicitTenantForEachMailWithoutChangingThreadState() {
    var first = composer.compose(mail("daily-enquiry-notification"), 7L);
    var second = composer.compose(mail("daily-enquiry-notification"), 8L);

    assertThat(first.html()).contains("Träger Sieben").doesNotContain("Träger Acht");
    assertThat(second.html()).contains("Träger Acht").doesNotContain("Träger Sieben");
  }

  @Test
  void refusesMissingFactsInsteadOfInventingDashes() {
    var incomplete = mail("enquiry-notification-consultant");
    incomplete.getTemplateData().removeIf(item -> "requestTopic".equals(item.getKey()));

    assertThatThrownBy(() -> composer.compose(incomplete, 7L))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("requestTopic");
  }

  @Test
  void refusesMissingOrMalformedTenantUrl() {
    var missing = mail("daily-enquiry-notification");
    missing.getTemplateData().removeIf(item -> "url".equals(item.getKey()));
    assertThatThrownBy(() -> composer.compose(missing, 7L))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("url");

    var malformed = mail("daily-enquiry-notification");
    malformed.getTemplateData().removeIf(item -> "url".equals(item.getKey()));
    malformed.addTemplateDataItem(new TemplateDataDTO().key("url").value("https://.invalid"));
    assertThatThrownBy(() -> composer.compose(malformed, 7L))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("url");
  }

  @Test
  void refusesUnsupportedOccasions() {
    assertThatThrownBy(() -> composer.compose(mail("free-text"), 7L))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("free-text");
  }

  @Test
  void composesEveryNewAppLanguageInBothMimeParts() {
    for (var language :
        List.of(LanguageCode.FR, LanguageCode.RU, LanguageCode.TI, LanguageCode.TR)) {
      var result = composer.compose(mail("daily-enquiry-notification").language(language), 7L);
      assertThat(result.html())
          .contains("<html lang=\"" + language.getValue().toLowerCase() + "\">");
      assertThat(result.subject()).isNotBlank().doesNotContain("Ihre Tagesübersicht");
      assertThat(result.text()).isNotBlank().doesNotContain("Ihre Tagesübersicht");
    }
  }

  @Test
  void refusesConflictingTenantMetadata() {
    var wrongTenant = mail("daily-enquiry-notification");
    wrongTenant.addTemplateDataItem(new TemplateDataDTO().key("tenantId").value("8"));

    assertThatThrownBy(() -> composer.compose(wrongTenant, 7L))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("tenantId");
  }

  private void brand(long tenantId, String name) {
    var branding = new EmailBranding(name, null, "#1c4f8f", null, null);
    when(brandingResolver.resolveNotification(tenantId, "https://tenant.example.org"))
        .thenReturn(branding);
    Map<String, String> values = new LinkedHashMap<>();
    values.put("platformName", name);
    values.put("offeringName", "Independent Platform");
    values.put("orgName", name);
    values.put("orgAddress", "Example Street 1");
    values.put("contactLine", "contact@example.org");
    values.put("logoUrl", "");
    values.put("primaryColor", "#1c4f8f");
    values.put("accentColor", "#1c4f8f");
    values.put("appUrl", "https://tenant.example.org");
    values.put("settingsUrl", "https://tenant.example.org/profile/einstellungen");
    values.put("privacyUrl", "https://tenant.example.org/datenschutz");
    values.put("imprintUrl", "https://tenant.example.org/impressum");
    values.put("unsubscribeUrl", "https://tenant.example.org/profile/einstellungen/email");
    when(brandValues.values(branding, tenantId)).thenReturn(values);
  }

  private MailDTO addonMessage(String text) {
    var mail = mail("addon-message");
    mail.addTemplateDataItem(new TemplateDataDTO().key("subject").value("Feedback zur Beratung"));
    mail.addTemplateDataItem(new TemplateDataDTO().key("text").value(text));
    mail.addTemplateDataItem(new TemplateDataDTO().key("actionLabel").value("Zur Befragung"));
    mail.addTemplateDataItem(
        new TemplateDataDTO()
            .key("actionPath")
            .value("/addons/befragungen/umfragen?addonParams=id%3D7"));
    return mail;
  }

  private MailDTO mail(String template) {
    return new MailDTO()
        .template(template)
        .email("recipient@example.org")
        .language(LanguageCode.DE)
        .dialect(Dialect.FORMAL)
        .templateData(
            new ArrayList<>(
                List.of(
                    new TemplateDataDTO().key("url").value("https://tenant.example.org"),
                    new TemplateDataDTO().key("requestTopic").value("Housing"),
                    new TemplateDataDTO().key("requestPostcode").value("12345"),
                    new TemplateDataDTO().key("requestReceivedAt").value("25 September 2026"),
                    new TemplateDataDTO().key("enquiries").value("3"),
                    new TemplateDataDTO().key("oldestRequestAge").value("2 days"),
                    new TemplateDataDTO().key("digestGeneratedAt").value("25 September 2026"))));
  }
}
