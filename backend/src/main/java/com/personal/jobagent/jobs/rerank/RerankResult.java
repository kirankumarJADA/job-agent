package com.personal.jobagent.jobs.rerank;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Result of the multi-stage reranking pipeline.
 */
public record RerankResult(
        UUID jobId,
        String title,
        boolean eligible,
        int overallScore,
        String recommendation,
        Map<String, Double> stageScores,
        List<String> matchedSkills,
        List<String> missingSkills,
        List<String> highlights,
        List<String> concerns,
        String narrativeWhy,
        String decisionSummary,
        List<ScoreFactor> factors,
        List<SkillEvidence> skillEvidence
) {
    /**
     * One matched posting skill: the confirmed profile skill it matched and how ({@code EXACT} same name, or
     * {@code SYNONYM} via Robin's curated synonym list). Never an AI similarity judgement.
     */
    public record SkillEvidence(String postingSkill, String confirmedSkill, String how) {}

    public RerankResult(UUID jobId, String title, boolean eligible, int overallScore, String recommendation,
                        Map<String, Double> stageScores, List<String> matchedSkills, List<String> missingSkills,
                        List<String> highlights, List<String> concerns, String narrativeWhy, String decisionSummary,
                        List<ScoreFactor> factors) {
        this(jobId, title, eligible, overallScore, recommendation, stageScores, matchedSkills, missingSkills,
                highlights, concerns, narrativeWhy, decisionSummary, factors, List.of());
    }

    /** Compatibility constructor for results that carry no factor list (Stage 1 disqualifications in old tests). */
    public RerankResult(UUID jobId, String title, boolean eligible, int overallScore, String recommendation,
                        Map<String, Double> stageScores, List<String> matchedSkills, List<String> missingSkills,
                        List<String> highlights, List<String> concerns, String narrativeWhy, String decisionSummary) {
        this(jobId, title, eligible, overallScore, recommendation, stageScores, matchedSkills, missingSkills,
                highlights, concerns, narrativeWhy, decisionSummary, List.of(), List.of());
    }

    /** The applied score of {@code key}, or null when that factor did not enter the score. */
    public Double factorScore(String key) {
        return factors.stream().filter(f -> f.key().equals(key) && f.applied()).map(ScoreFactor::score)
                .findFirst().orElse(null);
    }
}
