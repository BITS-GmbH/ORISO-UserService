package de.caritas.cob.userservice.api.service.addon;

import java.time.Instant;
import java.util.List;

/**
 * What an add-on asks for; every given criterion must hold. From is inclusive, until exclusive. The
 * agency, enquiry, acceptance and registration data of an advice seeker must hold for one and the
 * same session.
 *
 * @param role {@code asker} or {@code consultant}
 * @param accepted whether a counsellor accepted the enquiry; null for both
 * @param registration what the advice seeker's registration says; null for any
 * @param email whether an advice seeker gave an e-mail address; null for both
 * @param after last user id of the page before
 * @param limit users per page; 0 for the number only
 */
public record AddonAudienceQuery(
    Long tenantId,
    String role,
    List<Long> agencyIds,
    Instant registeredFrom,
    Instant registeredUntil,
    Instant enquiryFrom,
    Instant enquiryUntil,
    Boolean accepted,
    Registration registration,
    Boolean email,
    String after,
    Integer limit) {

  /**
   * Values of one list are alternatives, compared without case; the ages are both inclusive.
   *
   * @param topics names of main topics
   * @param postcodes the first one to five digits
   */
  public record Registration(
      Integer ageFrom,
      Integer ageTo,
      List<String> genders,
      List<String> relations,
      List<String> topics,
      List<String> postcodes) {

    boolean isEmpty() {
      return ageFrom == null
          && ageTo == null
          && isEmpty(genders)
          && isEmpty(relations)
          && isEmpty(topics)
          && isEmpty(postcodes);
    }

    static boolean isEmpty(List<String> values) {
      return values == null || values.isEmpty();
    }
  }
}
