package com.personal.jobagent.profile;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static com.personal.jobagent.profile.WorkEligibility.Status.REQUIRES_SPONSORSHIP;
import static com.personal.jobagent.profile.WorkEligibility.Status.UNKNOWN;
import static com.personal.jobagent.profile.WorkEligibility.Status.UNRESTRICTED;
import static com.personal.jobagent.profile.WorkEligibility.Uncertainty.CONTRADICTORY;
import static com.personal.jobagent.profile.WorkEligibility.Uncertainty.INVALID;
import static com.personal.jobagent.profile.WorkEligibility.Uncertainty.MISSING;
import static com.personal.jobagent.profile.WorkEligibility.Uncertainty.UNVERIFIED;
import static org.assertj.core.api.Assertions.assertThat;

/** The one reader of profiles.work_eligibility: every key style and value as real product paths write them. */
class WorkEligibilityTest {

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new HashMap<>();
        for (int i = 0; i < kv.length; i += 2) m.put((String) kv[i], kv[i + 1]);
        return m;
    }

    @Test
    void theApisCamelCaseEnumValuesResolve() {
        assertThat(WorkEligibility.assess(map("visaStatus", "REQUIRES_SPONSORSHIP")).status()).isEqualTo(REQUIRES_SPONSORSHIP);
        assertThat(WorkEligibility.assess(map("visaStatus", "NOT_REQUIRED")).status()).isEqualTo(UNRESTRICTED);
        assertThat(WorkEligibility.assess(map("visaStatus", "SETTLED_OR_CITIZEN", "rightToWork", true)).status())
                .isEqualTo(UNRESTRICTED);
    }

    @Test
    void theSeedsSnakeCaseLegacyValueResolves() {
        // Exactly what V002__seed.sql stores for the seeded candidate.
        var seeded = WorkEligibility.assessJson("{\"right_to_work_uk\": false, \"visa_status\": \"requires_sponsorship\"}");
        assertThat(seeded.status()).isEqualTo(REQUIRES_SPONSORSHIP);
        assertThat(WorkEligibility.assessJson("{\"right_to_work_uk\": true}").status()).isEqualTo(UNRESTRICTED);
        assertThat(WorkEligibility.assessJson("{\"rightToWork\": false}").status()).isEqualTo(REQUIRES_SPONSORSHIP);
    }

    @Test
    void missingInformationIsUnknownNeverAPass() {
        assertThat(WorkEligibility.assess(Map.of()).status()).isEqualTo(UNKNOWN);
        assertThat(WorkEligibility.assess(Map.of()).uncertainty()).isEqualTo(MISSING);
        assertThat(WorkEligibility.assess(null).status()).isEqualTo(UNKNOWN);
        assertThat(WorkEligibility.assessJson(null).uncertainty()).isEqualTo(MISSING);
        assertThat(WorkEligibility.assessJson("{}").uncertainty()).isEqualTo(MISSING);
    }

    @Test
    void visaHeldIsUnknownBecauseItDoesNotSettleSponsorship() {
        var held = WorkEligibility.assess(map("visaStatus", "VISA_HELD", "rightToWork", true));
        assertThat(held.status()).isEqualTo(UNKNOWN);
        assertThat(held.uncertainty()).isEqualTo(UNVERIFIED);
        assertThat(held.invalidOrContradictory()).isFalse();
    }

    @Test
    void malformedAndUnrecognisedValuesAreInvalid() {
        for (Map<String, Object> bad : java.util.List.of(
                map("visaStatus", "NOT_ELIGIBLE"),
                map("visaStatus", "NONE"),
                map("visa_status", "maybe"),
                map("rightToWork", "yes"),
                map("eligible", false))) {
            var assessment = WorkEligibility.assess(bad);
            assertThat(assessment.status()).as(bad.toString()).isEqualTo(UNKNOWN);
            assertThat(assessment.uncertainty()).as(bad.toString()).isEqualTo(INVALID);
            assertThat(assessment.invalidOrContradictory()).isTrue();
        }
        assertThat(WorkEligibility.assessJson("not json").uncertainty()).isEqualTo(INVALID);
        assertThat(WorkEligibility.assessJson("[1,2]").uncertainty()).isEqualTo(INVALID);
    }

    @Test
    void contradictoryStatementsAreUnknown() {
        for (Map<String, Object> contradictory : java.util.List.of(
                map("visaStatus", "REQUIRES_SPONSORSHIP", "rightToWork", true),
                map("visaStatus", "SETTLED_OR_CITIZEN", "right_to_work_uk", false),
                map("visaStatus", "NOT_REQUIRED", "visa_status", "REQUIRES_SPONSORSHIP"),
                map("rightToWork", true, "right_to_work_uk", false))) {
            var assessment = WorkEligibility.assess(contradictory);
            assertThat(assessment.status()).as(contradictory.toString()).isEqualTo(UNKNOWN);
            assertThat(assessment.uncertainty()).as(contradictory.toString()).isEqualTo(CONTRADICTORY);
        }
    }

    @Test
    void neverInfersFromAnythingButTheStatedKeys() {
        // Nationality, location or free text are not eligibility facts.
        var assessment = WorkEligibility.assess(map("nationality", "British", "location", "London", "note", "UK citizen"));
        assertThat(assessment.status()).isEqualTo(UNKNOWN);
        assertThat(assessment.uncertainty()).isEqualTo(MISSING);
    }

    @Test
    void sponsorshipPolicyRecognisesTheRealDatabaseValue() {
        assertThat(WorkEligibility.policyRequiresSponsorship("SPONSORSHIP_REQUIRED")).isTrue();
        assertThat(WorkEligibility.policyRequiresSponsorship("SHOW_ALL")).isFalse();
        assertThat(WorkEligibility.policyRequiresSponsorship("SPONSORSHIP_PREFERRED")).isFalse();
        assertThat(WorkEligibility.policyRequiresSponsorship(null)).isFalse();
    }

    @Test
    void validationAcceptsRealValuesAndRejectsTheRest() {
        assertThat(WorkEligibility.validationError(map("visaStatus", "REQUIRES_SPONSORSHIP"))).isNull();
        assertThat(WorkEligibility.validationError(map("visa_status", "requires_sponsorship", "right_to_work_uk", false))).isNull();
        assertThat(WorkEligibility.validationError(Map.of())).isNull();
        assertThat(WorkEligibility.validationError(null)).isNull();
        assertThat(WorkEligibility.validationError(map("visaStatus", "TOURIST"))).contains("visaStatus must be one of");
        assertThat(WorkEligibility.validationError(map("visa_status", "NONE"))).contains("visa_status must be one of");
        assertThat(WorkEligibility.validationError(map("rightToWork", "yes"))).contains("must be true or false");
        assertThat(WorkEligibility.validationError(map("visaStatus", "REQUIRES_SPONSORSHIP", "rightToWork", true)))
                .contains("contradictory");
    }

    @Test
    void declaredRightToWorkReadsEveryKeyStyle() {
        assertThat(WorkEligibility.declaredRightToWork(map("right_to_work_uk", false))).isFalse();
        assertThat(WorkEligibility.declaredRightToWork(map("rightToWork", true))).isTrue();
        assertThat(WorkEligibility.declaredRightToWork(map("rightToWork", true, "right_to_work_uk", false))).isNull();
        assertThat(WorkEligibility.declaredRightToWork(Map.of())).isNull();
    }
}
