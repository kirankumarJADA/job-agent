package com.personal.jobagent.jobs.rerank;

/**
 * One factor of a match score, exactly as it entered the score.
 *
 * @param key     stable identifier (skill, title, experience, salary, visa, location, career, difficulty)
 * @param label   short human label
 * @param weight  the candidate's configured weight (or the documented default)
 * @param applied whether the factor entered the score; an unapplied factor contributes neither score nor weight
 * @param score   0..1 when applied, otherwise null
 * @param basis   the evidence the factor rests on, or why it was not applied, in plain words
 */
public record ScoreFactor(String key, String label, int weight, boolean applied, Double score, String basis) {

    static ScoreFactor applied(String key, String label, int weight, double score, String basis) {
        return new ScoreFactor(key, label, weight, true, score, basis);
    }

    static ScoreFactor notApplied(String key, String label, int weight, String basis) {
        return new ScoreFactor(key, label, weight, false, null, basis);
    }

    /**
     * The documented formula: round(100 × Σ(weight × score) ÷ Σ(weight)) over applied factors with weight > 0;
     * {@value #NO_EVIDENCE_SCORE} when nothing applies (no evidence either way).
     */
    public static int overall(java.util.List<ScoreFactor> factors) {
        double weighted = 0.0;
        double total = 0.0;
        for (ScoreFactor f : factors) {
            if (f.applied() && f.weight() > 0) {
                weighted += f.weight() * f.score();
                total += f.weight();
            }
        }
        return total > 0.0 ? (int) Math.round(weighted / total * 100.0) : NO_EVIDENCE_SCORE;
    }

    /** Score when no factor has evidence to apply. */
    public static final int NO_EVIDENCE_SCORE = 50;
}
