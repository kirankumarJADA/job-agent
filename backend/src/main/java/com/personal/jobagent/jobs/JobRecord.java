package com.personal.jobagent.jobs;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

/**
 * A job posting as MATCH reads it. {@code salaryPeriod} is the provider's raw pay-period text (see
 * {@link SalaryComparison}); {@code lastSeenAt} and {@code deletedAt} carry the posting's lifecycle. The three
 * trailing fields are null on synthetic records built with the 21-argument constructor (tests); every record
 * loaded from the database carries them.
 */
public record JobRecord(
        UUID id,
        UUID sourceId,
        String externalId,
        UUID companyId,
        String companyNameRaw,
        String title,
        String locationRaw,
        String city,
        String country,
        String remoteType,
        String employmentType,
        String experienceLevel,
        BigDecimal salaryMin,
        BigDecimal salaryMax,
        String salaryCurrency,
        String descriptionText,
        List<String> skillsExtracted,
        String applicationUrl,
        String canonicalUrl,
        Instant postedAt,
        String status,
        String salaryPeriod,
        Instant lastSeenAt,
        Instant deletedAt
) {
    public JobRecord(UUID id, UUID sourceId, String externalId, UUID companyId, String companyNameRaw, String title,
                     String locationRaw, String city, String country, String remoteType, String employmentType,
                     String experienceLevel, BigDecimal salaryMin, BigDecimal salaryMax, String salaryCurrency,
                     String descriptionText, List<String> skillsExtracted, String applicationUrl, String canonicalUrl,
                     Instant postedAt, String status) {
        this(id, sourceId, externalId, companyId, companyNameRaw, title, locationRaw, city, country, remoteType,
                employmentType, experienceLevel, salaryMin, salaryMax, salaryCurrency, descriptionText, skillsExtracted,
                applicationUrl, canonicalUrl, postedAt, status, null, null, null);
    }

    /** A copy with the given pay period (tests and adapters that know it). */
    public JobRecord withSalaryPeriod(String period) {
        return new JobRecord(id, sourceId, externalId, companyId, companyNameRaw, title, locationRaw, city, country,
                remoteType, employmentType, experienceLevel, salaryMin, salaryMax, salaryCurrency, descriptionText,
                skillsExtracted, applicationUrl, canonicalUrl, postedAt, status, period, lastSeenAt, deletedAt);
    }

    /** A copy with the given lifecycle timestamps. */
    public JobRecord withLifecycle(Instant lastSeen, Instant deleted) {
        return new JobRecord(id, sourceId, externalId, companyId, companyNameRaw, title, locationRaw, city, country,
                remoteType, employmentType, experienceLevel, salaryMin, salaryMax, salaryCurrency, descriptionText,
                skillsExtracted, applicationUrl, canonicalUrl, postedAt, status, salaryPeriod, lastSeen, deleted);
    }
}
