package de.caritas.cob.userservice.api.service.addon;

import java.time.Instant;
import java.util.List;

/**
 * What an add-on asks for; every given criterion must hold. From is inclusive, until exclusive. The
 * agency, enquiry and acceptance of an advice seeker must hold for one and the same session.
 *
 * @param role {@code asker} or {@code consultant}
 * @param accepted whether a counsellor accepted the enquiry; null for both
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
    String after,
    Integer limit) {}
