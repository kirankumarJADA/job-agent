package com.personal.jobagent.jobs;

import com.personal.jobagent.llm.ModelRouter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Skill matching for MATCH scoring: which skills a posting lists does the candidate hold, judged ONLY from the
 * candidate's confirmed skills and only by deterministic rules:
 * <ol>
 *   <li><b>EXACT</b> — the same skill name, ignoring case and surrounding space.</li>
 *   <li><b>SYNONYM</b> — the same canonical skill in Robin's curated {@link SkillSynonymRegistry}
 *       (e.g. {@code ReactJS} = {@code React}); a fixed, reviewed list, not a model's opinion.</li>
 * </ol>
 *
 * <p>AI similarity is deliberately NOT used. An LLM rating such as "Kotlin is 0.8 like Java" is not evidence that the
 * candidate holds the posting's skill, its output is not reproducible (the same pair can score differently on two
 * uncached runs), a provider outage changed results, and an earlier cache design wrote outage zeros as if they were
 * judgements. So the score and the explanation depend only on the job's skills and the candidate's confirmed
 * skills: identical inputs always give identical results, with no model call, no cache read and no cache write.
 * The {@code skill_similarity_cache} table (V029) is left untouched and is not consulted. Nothing here ever writes
 * a skill to the candidate's profile: a matched posting skill never becomes a confirmed ({@code USER_VERIFIED})
 * skill.
 *
 * <p>The constructor keeps its {@link JdbcTemplate} and {@link ModelRouter} parameters for wiring compatibility;
 * neither is used.
 */
@Service
public class SemanticSkillMatcher {

    /** How a posting skill was matched to a confirmed skill. */
    public static final String EXACT = "EXACT";
    public static final String SYNONYM = "SYNONYM";

    public SemanticSkillMatcher(JdbcTemplate db, ModelRouter modelRouter) {
        // Intentionally unused: matching is deterministic and never consults a model or a cache (see class doc).
    }

    /**
     * A single matched posting skill: the candidate's confirmed skill it matched, the credit (always 1.0) and how it
     * matched ({@link #EXACT} or {@link #SYNONYM}).
     */
    public record SkillMatch(String jobSkill, String candidateSkill, double score, String source) {}

    /** Overall overlap: the ratio of listed skills matched, and each match. */
    public record SemanticOverlap(
            double ratio,
            List<SkillMatch> matches,
            int jobSkillCount,
            boolean candidateHasSkills
    ) {}

    /**
     * Deterministic overlap between a posting's listed skills and the candidate's confirmed skills. The result does
     * not depend on the iteration order of {@code candidateSkills}: when several confirmed skills share a canonical
     * form, an exact name match is preferred, then the alphabetically first.
     */
    public SemanticOverlap computeOverlap(List<String> jobSkills, Set<String> candidateSkills) {
        if (jobSkills == null || jobSkills.isEmpty()) {
            return new SemanticOverlap(0.5, List.of(), 0, candidateSkills != null && !candidateSkills.isEmpty());
        }
        if (candidateSkills == null || candidateSkills.isEmpty()) {
            return new SemanticOverlap(0.0, List.of(), jobSkills.size(), false);
        }
        // Sorted, so every tie-break below is independent of the caller's Set implementation.
        List<String> confirmed = candidateSkills.stream()
                .filter(c -> c != null && !c.isBlank())
                .sorted(Comparator.comparing((String c) -> c.trim().toLowerCase(Locale.ROOT)).thenComparing(c -> c))
                .toList();

        List<SkillMatch> matches = new ArrayList<>();
        long listed = 0;
        for (String jobSkill : jobSkills) {
            if (jobSkill == null || jobSkill.isBlank()) continue;
            listed++;
            String jobName = jobSkill.trim();
            String jobCanonical = SkillSynonymRegistry.canonicalise(jobSkill);
            String exact = confirmed.stream().filter(c -> c.trim().equalsIgnoreCase(jobName)).findFirst().orElse(null);
            if (exact != null) {
                matches.add(new SkillMatch(jobSkill, exact, 1.0, EXACT));
                continue;
            }
            confirmed.stream()
                    .filter(c -> SkillSynonymRegistry.canonicalise(c).equals(jobCanonical))
                    .findFirst()
                    .ifPresent(c -> matches.add(new SkillMatch(jobSkill, c, 1.0, SYNONYM)));
        }
        if (listed == 0) {
            return new SemanticOverlap(0.5, List.of(), 0, true);
        }
        double ratio = Math.min(1.0, matches.size() / (double) listed);
        return new SemanticOverlap(ratio, List.copyOf(matches), jobSkills.size(), true);
    }
}
