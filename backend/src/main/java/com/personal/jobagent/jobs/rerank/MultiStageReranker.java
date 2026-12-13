package com.personal.jobagent.jobs.rerank;

import com.personal.jobagent.jobs.EffectiveMatchingCriteria;
import com.personal.jobagent.jobs.HardFilterService;
import com.personal.jobagent.jobs.JobRecord;
import com.personal.jobagent.jobs.SemanticSkillMatcher;
import com.personal.jobagent.jobs.SeniorityClassifier;
import com.personal.jobagent.jobs.SkillSynonymRegistry;
import com.personal.jobagent.jobs.SponsorshipEvidence;
import com.personal.jobagent.jobs.TitleSynonymRegistry;
import com.personal.jobagent.preferences.PreferenceSetRecord;
import com.personal.jobagent.profile.ProfileRepository;
import com.personal.jobagent.profile.WorkEligibility;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Agent 1: Multi-stage intelligent job reranking engine.
 * <p>
 * Re-ranks candidate retrieval pools through a strict 5-stage pipeline:
 * 1. Hard Eligibility Gate (Title word-boundary regex, salary floor, location, remote, visa, exclusions)
 * 2. Semantic Skills Overlap (Exact, synonym-normalised, and semantic matching)
 * 3. Seniority Trajectory Alignment (Calibrated career progression curve)
 * 4. Title & Domain Affinity (Synonym families and domain proximity)
 * 5. Holistic Synthesis & Explainability Engine (Transparent score decomposition)
 */
@Service
public class MultiStageReranker {

    public static final int APPLY_THRESHOLD = 70;
    public static final int REVIEW_THRESHOLD = 50;
    /** Weight of the title-affinity factor (not one of the candidate-configurable scoringWeights categories). */
    public static final int DEFAULT_TITLE_WEIGHT = 25;

    private final ProfileRepository profileRepository;
    private final SemanticSkillMatcher semanticSkillMatcher;
    private final JdbcTemplate jdbcTemplate;

    @Autowired
    public MultiStageReranker(ProfileRepository profileRepository,
                              SemanticSkillMatcher semanticSkillMatcher,
                              @Autowired(required = false) JdbcTemplate jdbcTemplate) {
        this.profileRepository = profileRepository;
        this.semanticSkillMatcher = semanticSkillMatcher;
        this.jdbcTemplate = jdbcTemplate;
    }

    public MultiStageReranker(ProfileRepository profileRepository,
                              SemanticSkillMatcher semanticSkillMatcher) {
        this(profileRepository, semanticSkillMatcher, null);
    }

    /** The candidate's own profile statement, read through the shared {@link WorkEligibility} reader. */
    private boolean profileRequiresSponsorship(UUID profileId) {
        if (jdbcTemplate == null || profileId == null) return false;
        List<String> rows = jdbcTemplate.queryForList(
                "select coalesce(work_eligibility::text, '{}') from profiles where id = ?", String.class, profileId);
        return !rows.isEmpty() && WorkEligibility.assessJson(rows.get(0)).requiresSponsorship();
    }

    public RerankResult rerank(JobRecord job, UUID profileId, PreferenceSetRecord preferences) {
        return rerank(job, profileId, EffectiveMatchingCriteria.fromPreferences(profileId, preferences));
    }

    public RerankResult rerank(JobRecord job, UUID profileId, EffectiveMatchingCriteria criteria) {
        return rerank(job, profileId, criteria, null);
    }

    /**
     * As above, reusing an already-read work-eligibility assessment for the candidate (null = read it here).
     */
    public RerankResult rerank(JobRecord job, UUID profileId, EffectiveMatchingCriteria criteria,
                               WorkEligibility.Assessment knownEligibility) {
        if (criteria == null) {
            criteria = EffectiveMatchingCriteria.fromPreferences(profileId, null);
        }

        List<String> allowedTitles = criteria.targetTitles();
        List<String> allowedLocations = criteria.locations();
        List<String> allowedRemoteTypes = criteria.remoteTypes();
        List<String> allowedExperienceLevels = criteria.experienceLevels();
        Long salaryMinGbp = criteria.salaryMinGbp();
        String sponsorshipPolicy = criteria.sponsorshipPolicy();

        // ─────────────────────────────────────────────────────────────
        // STAGE 1: Hard Eligibility Gate
        // ─────────────────────────────────────────────────────────────
        boolean titleEligible = allowedTitles.isEmpty() || HardFilterService.matchesAnyTitle(job.title(), allowedTitles);
        boolean salaryEligible = HardFilterService.matchesSalary(job, salaryMinGbp);
        boolean remoteEligible = allowedRemoteTypes.isEmpty() || job.remoteType() == null
                || "UNKNOWN".equalsIgnoreCase(job.remoteType())
                || allowedRemoteTypes.stream().anyMatch(r -> r.equalsIgnoreCase(job.remoteType()));
        boolean locationEligible = allowedLocations.isEmpty() || HardFilterService.matchesLocation(job, allowedLocations);

        // Visa sponsorship: the same rule as HardFilterService. When the candidate requires sponsorship (the
        // SPONSORSHIP_REQUIRED policy OR their own profile statement, which a SHOW_ALL policy never cancels), only
        // trustworthy evidence of a sponsor licence is eligible; a recorded lack of licence and unknown sponsorship
        // are both disqualified, so reranking can never call eligible what the hard filter refuses. The same
        // effective requirement decides whether the visa category carries weight below.
        boolean policyRequiresSponsorship = WorkEligibility.policyRequiresSponsorship(sponsorshipPolicy);
        boolean profileNeedsSponsorship = knownEligibility != null
                ? knownEligibility.requiresSponsorship()
                : profileRequiresSponsorship(profileId);
        boolean sponsorshipRequired = policyRequiresSponsorship || profileNeedsSponsorship;
        boolean sponsorshipEligible = true;
        String sponsorshipReason = null;
        double visaScore = 1.0;
        if (sponsorshipRequired) {
            SponsorshipEvidence.Result evidence = SponsorshipEvidence.forCompany(jdbcTemplate, job.companyId());
            switch (evidence.level()) {
                case LICENSED -> visaScore = 1.0;
                case NOT_LICENSED -> {
                    sponsorshipEligible = false;
                    sponsorshipReason = "Employer is recorded as not holding a sponsor licence (NO_LICENCE)";
                    visaScore = 0.0;
                }
                case UNKNOWN -> {
                    sponsorshipEligible = false;
                    sponsorshipReason = "Employer sponsor licence is unverified: " + evidence.reason();
                    visaScore = 0.0;
                }
            }
        }

        // Excluded Keywords Check
        boolean exclusionsEligible = true;
        String matchedExcludedKeyword = null;
        if (criteria.excludedKeywords() != null && !criteria.excludedKeywords().isEmpty()) {
            String titleLower = job.title() != null ? job.title().toLowerCase(Locale.ROOT) : "";
            String descLower = job.descriptionText() != null ? job.descriptionText().toLowerCase(Locale.ROOT) : "";
            for (String kw : criteria.excludedKeywords()) {
                if (kw != null && !kw.isBlank()) {
                    String kwLower = kw.trim().toLowerCase(Locale.ROOT);
                    if (titleLower.contains(kwLower) || descLower.contains(kwLower)) {
                        exclusionsEligible = false;
                        matchedExcludedKeyword = kw.trim();
                        break;
                    }
                }
            }
        }

        // Excluded Companies Check
        boolean companyEligible = true;
        if (criteria.excludedCompanies() != null && !criteria.excludedCompanies().isEmpty() && job.companyNameRaw() != null) {
            String compLower = job.companyNameRaw().toLowerCase(Locale.ROOT);
            for (String exComp : criteria.excludedCompanies()) {
                if (exComp != null && !exComp.isBlank() && compLower.contains(exComp.trim().toLowerCase(Locale.ROOT))) {
                    companyEligible = false;
                    break;
                }
            }
        }

        if (!titleEligible || !salaryEligible || !remoteEligible || !locationEligible || !sponsorshipEligible || !exclusionsEligible || !companyEligible) {
            List<String> reasons = new ArrayList<>();
            if (!titleEligible) reasons.add("Title '" + job.title() + "' does not match target roles");
            if (!salaryEligible) reasons.add("Annual GBP salary is below your minimum (£" + salaryMinGbp + ")");
            if (!remoteEligible) reasons.add("Remote type '" + job.remoteType() + "' does not match preferences");
            if (!locationEligible) reasons.add("Location does not match target areas");
            if (!sponsorshipEligible) reasons.add(sponsorshipReason);
            if (!exclusionsEligible) reasons.add("Role matches excluded keyword '" + matchedExcludedKeyword + "'");
            if (!companyEligible) reasons.add("Company is in candidate's excluded companies list");

            return new RerankResult(
                    job.id(),
                    job.title(),
                    false,
                    0,
                    "SKIP",
                    Map.of(
                            "hard_eligibility", 0.0,
                            "skills_overlap", 0.0,
                            "seniority_alignment", 0.0,
                            "title_fit", 0.0,
                            "salary_fit", 0.0,
                            "visa_fit", visaScore
                    ),
                    List.of(),
                    job.skillsExtracted() != null ? job.skillsExtracted() : List.of(),
                    List.of(),
                    reasons,
                    "Disqualified by Stage 1 Hard Eligibility Gate: " + String.join("; ", reasons),
                    "Role failed hard eligibility criteria and was filtered out."
            );
        }

        // ─────────────────────────────────────────────────────────────
        // STAGES 2-5: the score. Every factor below is recorded exactly as it entered the score (ScoreFactor),
        // and the overall is computed from that same list, so the stored explanation can never disagree with it.
        // A factor with no evidence (the candidate set no preference, or the posting states nothing) is NOT
        // APPLIED: it adds neither score nor weight, so missing information neither helps nor hurts.
        // ─────────────────────────────────────────────────────────────
        Map<String, Object> configuredWeights = criteria.scoringWeights();
        // Defaults are the documented scoringWeights (ProfileRepository.DEFAULT_SCORING_WEIGHTS_JSON); "title" is
        // not a configurable category, so it always uses DEFAULT_TITLE_WEIGHT.
        int wSkill = weight(configuredWeights, "skill", 30);
        int wTitle = weight(configuredWeights, "title", DEFAULT_TITLE_WEIGHT);
        int wSeniority = weight(configuredWeights, "experience", 15);
        int wSalary = weight(configuredWeights, "salary", 10);
        int wLocation = weight(configuredWeights, "location", 10);
        int wVisa = weight(configuredWeights, "visa", 20);
        List<ScoreFactor> factors = new ArrayList<>();

        // Skills: only the candidate's confirmed Master Profile skills earn credit. Search-plan skills and
        // keywords and the preference keywordsInclude list describe what to search for, not what the candidate
        // can do, so they are never added here (they still drive discovery queries).
        Set<String> candidateSkills = profileId != null
                ? profileRepository.findConfirmedSkills(profileId).stream()
                .map(s -> s.name() == null ? "" : s.name().trim())
                .filter(s -> !s.isEmpty())
                .collect(java.util.stream.Collectors.toSet())
                : Set.of();
        List<String> jobSkills = job.skillsExtracted() != null ? job.skillsExtracted() : List.of();
        SemanticSkillMatcher.SemanticOverlap overlap = semanticSkillMatcher.computeOverlap(jobSkills, candidateSkills);
        List<String> matchedSkills = overlap.matches().stream()
                .map(SemanticSkillMatcher.SkillMatch::candidateSkill)
                .toList();
        Set<String> matchedJobSkillsLower = overlap.matches().stream()
                .map(m -> m.jobSkill().toLowerCase(Locale.ROOT).trim())
                .collect(java.util.stream.Collectors.toSet());
        List<String> missingSkills = jobSkills.stream()
                .filter(js -> js != null && !matchedJobSkillsLower.contains(js.toLowerCase(Locale.ROOT).trim()))
                .toList();
        if (jobSkills.isEmpty()) {
            factors.add(ScoreFactor.notApplied("skill", "Skills", wSkill,
                    "The posting lists no skills, so skills were not scored."));
        } else if (candidateSkills.isEmpty()) {
            factors.add(ScoreFactor.applied("skill", "Skills", wSkill, 0.0,
                    "Your profile has no confirmed skills yet, so none of the " + jobSkills.size()
                            + " skills the posting lists could be matched."));
        } else {
            long exactCount = overlap.matches().stream().filter(m -> SemanticSkillMatcher.EXACT.equals(m.source())).count();
            long synonymCount = overlap.matches().size() - exactCount;
            factors.add(ScoreFactor.applied("skill", "Skills", wSkill, overlap.ratio(),
                    "Matched " + matchedSkills.size() + " of the " + jobSkills.size()
                            + " skills the posting lists, using only skills confirmed on your profile ("
                            + exactCount + " by the same name, " + synonymCount
                            + " via Robin's curated synonym list). " + AI_SIMILARITY_NOTE));
        }

        // Seniority: only when the candidate targets levels AND the posting states one (an unstated level is
        // never assumed to be MID).
        SeniorityClassifier.Level jobSeniority = SeniorityClassifier.classifyJobOrNull(job.experienceLevel(), job.title());
        boolean levelsUsable = allowedExperienceLevels.stream().anyMatch(l -> SeniorityClassifier.parseLevel(l) != null);
        double seniorityScore = 0.0;
        if (!levelsUsable) {
            factors.add(ScoreFactor.notApplied("experience", "Experience level", wSeniority,
                    "You have not set an experience level, so seniority was not scored."));
        } else if (jobSeniority == null) {
            factors.add(ScoreFactor.notApplied("experience", "Experience level", wSeniority,
                    "The posting states no seniority, so seniority was not scored."));
        } else {
            seniorityScore = computeCalibratedSeniority(jobSeniority, allowedExperienceLevels);
            factors.add(ScoreFactor.applied("experience", "Experience level", wSeniority, seniorityScore,
                    "The posting is " + jobSeniority.name() + "; you target " + String.join(", ", allowedExperienceLevels) + "."));
        }

        // Title affinity: graded similarity to the candidate's target titles.
        double titleScore = 0.0;
        if (allowedTitles.isEmpty()) {
            factors.add(ScoreFactor.notApplied("title", "Role title", wTitle,
                    "You have not set target titles, so title fit was not scored."));
        } else if (job.title() == null || job.title().isBlank()) {
            factors.add(ScoreFactor.notApplied("title", "Role title", wTitle,
                    "The posting has no title, so title fit was not scored."));
        } else {
            titleScore = computeCalibratedTitleScore(job.title(), allowedTitles);
            factors.add(ScoreFactor.applied("title", "Role title", wTitle, titleScore,
                    "'" + job.title() + "' against your target titles (" + String.join(", ", allowedTitles) + ")."));
        }

        // Salary: only a comparable (GBP, annual or monthly) salary against the candidate's annual minimum.
        com.personal.jobagent.jobs.SalaryComparison.Result salary = com.personal.jobagent.jobs.SalaryComparison.of(job);
        double salaryScore = 0.0;
        if (salaryMinGbp == null || salaryMinGbp <= 0) {
            factors.add(ScoreFactor.notApplied("salary", "Salary", wSalary,
                    "You have not set a minimum salary, so salary was not scored."));
        } else if (!salary.comparable()) {
            factors.add(ScoreFactor.notApplied("salary", "Salary", wSalary,
                    "Salary was not scored: " + salary.reason() + "."));
        } else {
            salaryScore = computeSalaryFit(salary.annualUpperBound(), salaryMinGbp);
            factors.add(ScoreFactor.applied("salary", "Salary", wSalary, salaryScore,
                    "Up to £" + salary.annualUpperBound().stripTrailingZeros().toPlainString() + " a year ("
                            + salary.reason() + ") against your minimum of £" + salaryMinGbp + "."));
        }

        // Sponsorship: scored only for a candidate who needs it; reaching here means Stage 1 found a confirmed
        // register licence (anything else is disqualified above).
        if (sponsorshipRequired) {
            String who = profileNeedsSponsorship ? "Your profile states you require visa sponsorship"
                    : "Your preferences require visa sponsorship";
            factors.add(ScoreFactor.applied("visa", "Visa sponsorship", wVisa, visaScore,
                    who + "; the employer holds a sponsor licence on the Home Office register."));
        } else {
            factors.add(ScoreFactor.notApplied("visa", "Visa sponsorship", wVisa,
                    "Neither your profile nor your preferences say you need visa sponsorship, so sponsorship was not scored."));
        }

        // Location and workplace type are hard requirements: a job reaching here already satisfies them, so
        // counting them again would only inflate every eligible job equally.
        factors.add(ScoreFactor.notApplied("location", "Location & workplace", wLocation,
                allowedLocations.isEmpty() && allowedRemoteTypes.isEmpty()
                        ? "You have not set a location or workplace preference."
                        : "Your location and workplace preferences are hard requirements this job meets; they are not scored again."));
        factors.add(ScoreFactor.notApplied("career", "Career", weight(configuredWeights, "career", 0),
                "Robin has no computed career signal yet, so this weight is not used."));
        factors.add(ScoreFactor.notApplied("difficulty", "Difficulty", weight(configuredWeights, "difficulty", 0),
                "Robin has no computed difficulty signal yet, so this weight is not used."));

        int overall = ScoreFactor.overall(factors);
        String recommendation = overall >= APPLY_THRESHOLD ? "APPLY"
                : overall >= REVIEW_THRESHOLD ? "REVIEW" : "SKIP";

        List<String> highlights = new ArrayList<>();
        List<String> concerns = new ArrayList<>();
        List<RerankResult.SkillEvidence> skillEvidence = overlap.matches().stream()
                .map(m -> new RerankResult.SkillEvidence(m.jobSkill(), m.candidateSkill(), m.source()))
                .toList();
        if (!matchedSkills.isEmpty()) {
            highlights.add("Matched " + matchedSkills.size() + " of " + jobSkills.size() + " listed skills with your "
                    + "confirmed skills (" + String.join(", ", skillEvidence.stream().map(e ->
                            SemanticSkillMatcher.EXACT.equals(e.how()) ? e.confirmedSkill()
                                    : e.postingSkill() + " = your " + e.confirmedSkill() + ", curated synonym").toList())
                    + ")");
        }
        if (!missingSkills.isEmpty()) {
            concerns.add("Listed skills not on your confirmed profile: "
                    + String.join(", ", missingSkills.stream().limit(5).toList())
                    + (missingSkills.size() > 5 ? " (+" + (missingSkills.size() - 5) + " more)" : ""));
        }
        for (ScoreFactor f : factors) {
            if (!f.applied() || "skill".equals(f.key()) || "visa".equals(f.key())) continue;
            if (f.score() >= 0.85) highlights.add(f.label() + " fits well (" + Math.round(f.score() * 100) + "%)");
            else if (f.score() < 0.6) concerns.add(f.label() + " fits poorly (" + Math.round(f.score() * 100) + "%)");
        }
        if (sponsorshipRequired) {
            highlights.add("Employer holds a sponsor licence (Home Office register)");
        }
        if (salaryMinGbp != null && salaryMinGbp > 0 && !salary.comparable()) {
            concerns.add("Salary not compared: " + salary.reason());
        }

        StringBuilder narrative = new StringBuilder("Scored " + overall + "/100 (" + recommendation + "). ");
        for (ScoreFactor f : factors) {
            if (f.applied()) {
                narrative.append(f.label()).append(" ").append(Math.round(f.score() * 100)).append("% (weight ")
                        .append(f.weight()).append("): ").append(f.basis()).append(" ");
            }
        }
        long appliedCount = factors.stream().filter(f -> f.applied() && f.weight() > 0).count();
        if (appliedCount == 0) {
            narrative.append("No factor had evidence to score, so the score is the neutral ")
                    .append(ScoreFactor.NO_EVIDENCE_SCORE).append(". ");
        }
        for (ScoreFactor f : factors) {
            if (!f.applied()) narrative.append(f.basis()).append(" ");
        }

        String decision = switch (recommendation) {
            case "APPLY" -> "Score " + overall + " meets the APPLY threshold (" + APPLY_THRESHOLD + "). Passed to application review.";
            case "REVIEW" -> "Score " + overall + " qualifies for manual candidate review (" + REVIEW_THRESHOLD + "-" + (APPLY_THRESHOLD - 1) + ").";
            default -> "Score " + overall + " is below the review threshold (" + REVIEW_THRESHOLD + ").";
        };

        // Per-stage scores under their long-standing names, for applied factors only.
        Map<String, String> stageNames = Map.of("skill", "skills_overlap", "experience", "seniority_alignment",
                "title", "title_fit", "salary", "salary_fit", "visa", "visa_fit");
        Map<String, Double> stageScores = new LinkedHashMap<>();
        stageScores.put("hard_eligibility", 1.0);
        for (ScoreFactor f : factors) {
            if (f.applied() && stageNames.containsKey(f.key())) stageScores.put(stageNames.get(f.key()), f.score());
        }

        return new RerankResult(
                job.id(),
                job.title(),
                true,
                overall,
                recommendation,
                stageScores,
                matchedSkills,
                missingSkills,
                highlights,
                concerns,
                narrative.toString().trim(),
                decision,
                List.copyOf(factors),
                skillEvidence
        );
    }

    /** Stated wherever skills are scored: the score never rests on an AI similarity judgement. */
    public static final String AI_SIMILARITY_NOTE =
            "AI similarity between different skills is not used in this score.";

    private static int weight(Map<String, Object> configured, String key, int fallback) {
        if (configured != null && configured.get(key) instanceof Number n) {
            return Math.max(0, n.intValue());
        }
        return fallback;
    }

    /**
     * Calibrated Seniority Progression:
     * Aligns target levels smoothly without allowing higher-salary mid roles to leapfrog entry-level roles
     * when the candidate explicitly targets entry/junior.
     */
    public static double computeCalibratedSeniority(SeniorityClassifier.Level jobLevel, List<String> candidateLevels) {
        if (candidateLevels == null || candidateLevels.isEmpty()) {
            return 0.80; // Unconstrained
        }

        Set<SeniorityClassifier.Level> preferred = new HashSet<>();
        for (String lvl : candidateLevels) {
            SeniorityClassifier.Level parsed = SeniorityClassifier.parseLevel(lvl);
            if (parsed != null) preferred.add(parsed);
        }

        if (preferred.isEmpty()) {
            return 0.80;
        }

        // Exact match in preferred set
        if (preferred.contains(jobLevel)) {
            // When candidate targets ENTRY (junior/career starter), reward exact ENTRY foundation roles (1.0)
            // and apply progression calibration (0.92) to MID roles to protect entry-level trajectory
            if (preferred.contains(SeniorityClassifier.Level.ENTRY)) {
                if (jobLevel == SeniorityClassifier.Level.ENTRY) {
                    return 1.0;
                }
                if (jobLevel == SeniorityClassifier.Level.MID) {
                    return 0.92;
                }
            }
            return 1.0;
        }

        // Distance penalty
        int minDistance = Integer.MAX_VALUE;
        for (SeniorityClassifier.Level p : preferred) {
            int dist = Math.abs(p.ordinal() - jobLevel.ordinal());
            if (dist < minDistance) {
                minDistance = dist;
            }
        }

        return switch (minDistance) {
            case 1 -> 0.70;
            case 2 -> 0.40;
            default -> 0.15;
        };
    }

    public static double computeCalibratedTitleScore(String jobTitle, List<String> allowedTitles) {
        if (allowedTitles == null || allowedTitles.isEmpty()) return 1.0;
        if (jobTitle == null || jobTitle.isBlank()) return 0.5;

        // Exact phrase match
        for (String target : allowedTitles) {
            if (jobTitle.equalsIgnoreCase(target.trim())) {
                return 1.0;
            }
        }

        // Word-boundary match
        if (HardFilterService.matchesAnyTitle(jobTitle, allowedTitles)) {
            return 0.95;
        }

        // Synonym match
        for (String target : allowedTitles) {
            if (TitleSynonymRegistry.areSynonyms(target, jobTitle)) {
                return 0.88;
            }
        }

        // Domain token overlap
        String normJob = jobTitle.toLowerCase(Locale.ROOT);
        for (String target : allowedTitles) {
            String normTarget = target.toLowerCase(Locale.ROOT);
            for (String word : normTarget.split("\\s+")) {
                if (word.length() > 3 && normJob.contains(word)) {
                    return 0.65;
                }
            }
        }

        return 0.30;
    }

    private static double computeSalaryFit(Number offering, Long minimum) {
        if (minimum == null || minimum <= 0) return 1.0;
        if (offering == null) return 0.5;

        double offer = offering.doubleValue();
        double want = minimum.doubleValue();
        if (offer >= want) return 1.0;
        if (offer < want * 0.80) return 0.0;

        return (offer - (want * 0.80)) / (want * 0.20);
    }
}
