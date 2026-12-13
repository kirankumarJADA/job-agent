package com.personal.jobagent.jobs;

import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Date;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * What Robin actually knows about an employer's sponsor licence, read from {@code sponsor_records}.
 *
 * <p>Only a record that is trustworthy counts:
 * <ul>
 *   <li>its {@code source} is the Home Office sponsor register. Nothing else confirms anything:
 *       {@code AI_INFERENCE}, {@code JOB_AD_TEXT} and {@code KNOWN_HISTORY} are not verification, and
 *       {@code USER_INPUT} is an unverified claim that would be shared across every candidate, because
 *       {@code sponsor_records} is keyed by company and has no owner;</li>
 *   <li>its {@code confidence} is at least {@value #MIN_CONFIDENCE};</li>
 *   <li>it is at most {@value #MAX_AGE_DAYS} days old ({@code valid_as_of}, else {@code fetched_at});</li>
 *   <li>its {@code licence_indicator} is exactly {@code CONFIRMED} or {@code NO_LICENCE}
 *       (the column is free text; anything else proves nothing).</li>
 * </ul>
 * The newest trustworthy record decides. With none, or with no company linked to the job, the answer is
 * {@link Level#UNKNOWN}: never a licence, and never a refusal either.
 */
public final class SponsorshipEvidence {

    public enum Level { LICENSED, NOT_LICENSED, UNKNOWN }

    public record Result(Level level, String reason) {}

    static final double MIN_CONFIDENCE = 0.90;
    static final long MAX_AGE_DAYS = 365;
    private static final Set<String> TRUSTED_SOURCES = Set.of("HOME_OFFICE_REGISTER");

    private SponsorshipEvidence() {
    }

    public static Result forCompany(JdbcTemplate db, UUID companyId) {
        return forCompany(db, companyId, Instant.now());
    }

    static Result forCompany(JdbcTemplate db, UUID companyId, Instant now) {
        if (companyId == null) {
            return new Result(Level.UNKNOWN, "the job is not linked to a known employer");
        }
        if (db == null) {
            return new Result(Level.UNKNOWN, "no sponsorship records are available");
        }
        List<Map<String, Object>> rows = db.queryForList("""
                select source, licence_indicator, confidence, valid_as_of, fetched_at
                from sponsor_records
                where company_id = ? and source = 'HOME_OFFICE_REGISTER'
                order by fetched_at desc
                limit 1
                """, companyId);
        if (rows.isEmpty()) {
            return new Result(Level.UNKNOWN, "no trustworthy sponsor-licence record exists for this employer");
        }
        Map<String, Object> row = rows.get(0);
        String source = String.valueOf(row.get("source"));
        if (!TRUSTED_SOURCES.contains(source)) {
            return new Result(Level.UNKNOWN, "the sponsor-licence record comes from an untrusted source");
        }
        Object confidence = row.get("confidence");
        if (!(confidence instanceof Number n) || n.doubleValue() < MIN_CONFIDENCE) {
            return new Result(Level.UNKNOWN, "the sponsor-licence record has low or no confidence");
        }
        Instant asOf = asOf(row.get("valid_as_of"), row.get("fetched_at"));
        if (asOf == null || Duration.between(asOf, now).toDays() > MAX_AGE_DAYS) {
            return new Result(Level.UNKNOWN, "the sponsor-licence record is out of date");
        }
        Object indicator = row.get("licence_indicator");
        String value = indicator == null ? "" : String.valueOf(indicator).trim().toUpperCase(Locale.ROOT);
        return switch (value) {
            case "CONFIRMED" -> new Result(Level.LICENSED, "the employer holds a sponsor licence (" + source + ")");
            case "NO_LICENCE" -> new Result(Level.NOT_LICENSED, "the employer does not hold a sponsor licence (" + source + ")");
            default -> new Result(Level.UNKNOWN, "the sponsor-licence record does not state a licence");
        };
    }

    private static Instant asOf(Object validAsOf, Object fetchedAt) {
        if (validAsOf instanceof Date d) return d.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC);
        if (validAsOf instanceof java.time.LocalDate ld) return ld.atStartOfDay().toInstant(ZoneOffset.UTC);
        if (fetchedAt instanceof Timestamp t) return t.toInstant();
        if (fetchedAt instanceof java.time.OffsetDateTime o) return o.toInstant();
        if (fetchedAt instanceof Instant i) return i;
        return null;
    }
}
