package com.personal.jobagent.profile;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The one reader of a candidate's work eligibility ({@code profiles.work_eligibility}).
 *
 * <p>That jsonb has been written in two key styles: the API's camelCase ({@code visaStatus},
 * {@code rightToWork}) and the V002 seed's snake_case ({@code visa_status}, {@code right_to_work_uk}),
 * with {@link VisaStatus} values or the seed's legacy lowercase {@code requires_sponsorship}. Every
 * consumer used to parse it differently, and the automatic-submission gates looked for keys and values
 * nothing writes. This class reads every form and resolves it to one of three states:
 *
 * <ul>
 *   <li>{@link Status#REQUIRES_SPONSORSHIP}: the candidate states they need sponsorship
 *       ({@code REQUIRES_SPONSORSHIP}), or that they have no right to work.</li>
 *   <li>{@link Status#UNRESTRICTED}: the candidate states they need no sponsorship
 *       ({@code NOT_REQUIRED}, {@code SETTLED_OR_CITIZEN}) or that they have the right to work.</li>
 *   <li>{@link Status#UNKNOWN}: nothing stated, {@code VISA_HELD} (a visa may still be time-limited or
 *       tied to an employer), an unrecognised or malformed value, or statements that contradict each other.</li>
 * </ul>
 *
 * <p>It reads only what the candidate stated. It never infers eligibility from nationality, location,
 * job text or anything else, and the profile holds no third-party verification, so these are the
 * candidate's own declared facts.
 */
public final class WorkEligibility {

    public enum Status { REQUIRES_SPONSORSHIP, UNRESTRICTED, UNKNOWN }

    /** Why a status is {@link Status#UNKNOWN}; {@link #NONE} for a known status. */
    public enum Uncertainty {
        NONE,
        /** Nothing stated at all. */
        MISSING,
        /** A recognised status that does not settle sponsorship ({@code VISA_HELD}). */
        UNVERIFIED,
        /** A value that is not a recognised status or boolean, or an explicit "not eligible". */
        INVALID,
        /** Two statements that disagree. */
        CONTRADICTORY
    }

    public record Assessment(Status status, Uncertainty uncertainty, String reason) {
        public boolean requiresSponsorship() {
            return status == Status.REQUIRES_SPONSORSHIP;
        }

        public boolean unknown() {
            return status == Status.UNKNOWN;
        }

        /**
         * Unknown because the stated facts are wrong or disagree, not merely absent or unsettled. Such a
         * profile is refused even on a candidate-approved (manual) submission.
         */
        public boolean invalidOrContradictory() {
            return uncertainty == Uncertainty.INVALID || uncertainty == Uncertainty.CONTRADICTORY;
        }
    }

    private static final List<String> VISA_KEYS = List.of("visaStatus", "visa_status");
    private static final List<String> RIGHT_TO_WORK_KEYS =
            List.of("rightToWork", "right_to_work", "rightToWorkUk", "right_to_work_uk");
    private static final ObjectMapper JSON = new ObjectMapper();

    private WorkEligibility() {
    }

    /** True when a preference policy states the candidate requires sponsorship (the V001 value, or the legacy alias). */
    public static boolean policyRequiresSponsorship(String policy) {
        if (policy == null) return false;
        String p = policy.trim();
        return "SPONSORSHIP_REQUIRED".equalsIgnoreCase(p) || "REQUIRED".equalsIgnoreCase(p);
    }

    /** Reads the jsonb text as stored. Unparseable JSON is {@link Uncertainty#INVALID}, never a pass. */
    public static Assessment assessJson(String json) {
        if (json == null || json.isBlank()) {
            return assess(Map.of());
        }
        Object parsed;
        try {
            parsed = JSON.readValue(json, Object.class);
        } catch (Exception e) {
            return unknown(Uncertainty.INVALID, "work eligibility is not valid JSON");
        }
        if (!(parsed instanceof Map<?, ?> map)) {
            return unknown(Uncertainty.INVALID, "work eligibility is not a JSON object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> typed = (Map<String, Object>) map;
        return assess(typed);
    }

    public static Assessment assess(Map<String, Object> workEligibility) {
        if (workEligibility == null) {
            workEligibility = Map.of();
        }

        // Visa status, from either key. Two keys that disagree are contradictory.
        List<String> visaValues = new ArrayList<>();
        for (String key : VISA_KEYS) {
            Object raw = workEligibility.get(key);
            if (raw != null && !String.valueOf(raw).isBlank()) visaValues.add(normalise(raw));
        }
        if (visaValues.stream().distinct().count() > 1) {
            return unknown(Uncertainty.CONTRADICTORY, "visaStatus and visa_status disagree");
        }
        VisaStatus visa = null;
        if (!visaValues.isEmpty()) {
            visa = parseVisaStatus(visaValues.get(0));
            if (visa == null) {
                return unknown(Uncertainty.INVALID, "visa status '" + visaValues.get(0) + "' is not a recognised status");
            }
        }

        // Right to work, from any key. Must be a real boolean; two keys that disagree are contradictory.
        List<Boolean> rightToWorkValues = new ArrayList<>();
        for (String key : RIGHT_TO_WORK_KEYS) {
            if (!workEligibility.containsKey(key) || workEligibility.get(key) == null) continue;
            Boolean value = parseBoolean(workEligibility.get(key));
            if (value == null) {
                return unknown(Uncertainty.INVALID, key + " is not true or false");
            }
            rightToWorkValues.add(value);
        }
        if (rightToWorkValues.stream().distinct().count() > 1) {
            return unknown(Uncertainty.CONTRADICTORY, "the right-to-work keys disagree");
        }
        Boolean rightToWork = rightToWorkValues.isEmpty() ? null : rightToWorkValues.get(0);

        // An explicit "not eligible" (the old gates' key) is never a known status.
        if (workEligibility.containsKey("eligible")) {
            Boolean eligible = parseBoolean(workEligibility.get("eligible"));
            if (eligible == null) {
                return unknown(Uncertainty.INVALID, "eligible is not true or false");
            }
            if (!eligible) {
                return unknown(Uncertainty.INVALID, "the profile states the candidate is not eligible to work");
            }
        }

        if (visa == null && rightToWork == null) {
            return unknown(Uncertainty.MISSING, "no visa status or right to work is stated");
        }
        if (visa == VisaStatus.VISA_HELD) {
            return unknown(Uncertainty.UNVERIFIED, "VISA_HELD does not settle whether sponsorship is needed");
        }
        if (visa == VisaStatus.REQUIRES_SPONSORSHIP) {
            if (Boolean.TRUE.equals(rightToWork)) {
                return unknown(Uncertainty.CONTRADICTORY, "requires sponsorship but also states a right to work");
            }
            return known(Status.REQUIRES_SPONSORSHIP, "the candidate states they require sponsorship");
        }
        if (visa == VisaStatus.NOT_REQUIRED || visa == VisaStatus.SETTLED_OR_CITIZEN) {
            if (Boolean.FALSE.equals(rightToWork)) {
                return unknown(Uncertainty.CONTRADICTORY, visa + " but also states no right to work");
            }
            return known(Status.UNRESTRICTED, "the candidate states " + visa);
        }
        // Only a right-to-work statement.
        return Boolean.TRUE.equals(rightToWork)
                ? known(Status.UNRESTRICTED, "the candidate states they have the right to work")
                : known(Status.REQUIRES_SPONSORSHIP, "the candidate states they have no right to work");
    }

    /**
     * The right-to-work value the candidate stated, from any key style: {@code null} when absent, not a
     * boolean, or stated twice with different values.
     */
    public static Boolean declaredRightToWork(Map<String, Object> workEligibility) {
        if (workEligibility == null) return null;
        Boolean found = null;
        for (String key : RIGHT_TO_WORK_KEYS) {
            if (!workEligibility.containsKey(key) || workEligibility.get(key) == null) continue;
            Boolean value = parseBoolean(workEligibility.get(key));
            if (value == null || (found != null && !found.equals(value))) return null;
            found = value;
        }
        return found;
    }

    /**
     * Validation for values a client sends: {@code null} when acceptable, otherwise the message. A visa
     * status must be a {@link VisaStatus} (the seed's legacy lowercase spelling of one is accepted, because
     * the profile page sends the stored value back unchanged), right-to-work keys must be booleans, and the
     * statements must not contradict each other.
     */
    public static String validationError(Map<String, Object> workEligibility) {
        if (workEligibility == null) return null;
        for (String key : VISA_KEYS) {
            Object raw = workEligibility.get(key);
            if (raw == null) continue;
            if (parseVisaStatus(normalise(raw)) == null) {
                return key + " must be one of " + Arrays.toString(VisaStatus.values());
            }
        }
        for (String key : RIGHT_TO_WORK_KEYS) {
            Object raw = workEligibility.get(key);
            if (raw != null && !(raw instanceof Boolean)) {
                return key + " must be true or false";
            }
        }
        Object eligible = workEligibility.get("eligible");
        if (eligible != null && !(eligible instanceof Boolean)) {
            return "eligible must be true or false";
        }
        Assessment assessment = assess(workEligibility);
        if (assessment.uncertainty() == Uncertainty.CONTRADICTORY) {
            return "work eligibility is contradictory: " + assessment.reason();
        }
        return null;
    }

    private static VisaStatus parseVisaStatus(String normalised) {
        for (VisaStatus v : VisaStatus.values()) {
            if (v.name().equals(normalised)) return v;
        }
        return null;
    }

    /** Upper case with spaces and hyphens as underscores, so the seed's {@code requires_sponsorship} reads as the enum. */
    private static String normalise(Object raw) {
        return String.valueOf(raw).trim().toUpperCase(Locale.ROOT).replace('-', '_').replace(' ', '_');
    }

    private static Boolean parseBoolean(Object raw) {
        if (raw instanceof Boolean b) return b;
        if (raw instanceof String s) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            if (t.equals("true")) return Boolean.TRUE;
            if (t.equals("false")) return Boolean.FALSE;
        }
        return null;
    }

    private static Assessment known(Status status, String reason) {
        return new Assessment(status, Uncertainty.NONE, reason);
    }

    private static Assessment unknown(Uncertainty uncertainty, String reason) {
        return new Assessment(Status.UNKNOWN, uncertainty, reason);
    }
}
