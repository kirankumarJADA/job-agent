package com.personal.jobagent.jobs;

import java.math.BigDecimal;
import java.util.Locale;

/**
 * Whether a posting's salary can be compared with a candidate's annual GBP minimum, and if so its annual GBP
 * figures. Nothing is invented:
 * <ul>
 *   <li>Only GBP is compared. Robin holds no exchange rates, so any other currency is {@link State#NOT_COMPARABLE}.</li>
 *   <li>Annual figures are used as stated; monthly figures are multiplied by 12 (calendar arithmetic, no
 *       assumption). Hourly, daily and weekly pay would need assumed working hours or weeks, so they are
 *       {@link State#NOT_COMPARABLE}.</li>
 *   <li>A missing currency or pay period is {@link State#UNKNOWN}: the figure is not assumed to be annual GBP.</li>
 * </ul>
 * Lenient matching gives UNKNOWN and NOT_COMPARABLE salaries the benefit of the doubt (they are not compared);
 * strict autonomous evaluation refuses them.
 */
public final class SalaryComparison {

    public enum State { COMPARABLE, NO_SALARY, UNKNOWN, NOT_COMPARABLE }

    public enum Period { ANNUAL, MONTHLY, WEEKLY, DAILY, HOURLY, UNSTATED, UNRECOGNISED }

    /** {@code annualMin}/{@code annualMax} are set only when {@code state} is COMPARABLE. */
    public record Result(State state, BigDecimal annualMin, BigDecimal annualMax, String reason) {
        public boolean comparable() {
            return state == State.COMPARABLE;
        }

        /** The highest annual GBP figure the posting offers, for a minimum-salary comparison. */
        public BigDecimal annualUpperBound() {
            return annualMax != null ? annualMax : annualMin;
        }
    }

    private SalaryComparison() {}

    public static Period period(String raw) {
        if (raw == null || raw.isBlank()) return Period.UNSTATED;
        String p = raw.trim().toLowerCase(Locale.ROOT).replace('_', ' ').replace('-', ' ');
        if (p.matches(".*\\b(year|yearly|annual|annually|annum|yr|pa|p\\.a\\.)\\b.*")) return Period.ANNUAL;
        if (p.matches(".*\\b(month|monthly|mo)\\b.*")) return Period.MONTHLY;
        if (p.matches(".*\\b(week|weekly|wk)\\b.*")) return Period.WEEKLY;
        if (p.matches(".*\\b(day|daily)\\b.*")) return Period.DAILY;
        if (p.matches(".*\\b(hour|hourly|hr)\\b.*")) return Period.HOURLY;
        return Period.UNRECOGNISED;
    }

    public static Result of(JobRecord job) {
        BigDecimal min = job.salaryMin();
        BigDecimal max = job.salaryMax();
        if (min == null && max == null) {
            return new Result(State.NO_SALARY, null, null, "the posting states no salary");
        }
        String currency = job.salaryCurrency() == null ? "" : job.salaryCurrency().trim().toUpperCase(Locale.ROOT);
        if (currency.isEmpty()) {
            return new Result(State.UNKNOWN, null, null, "the posting does not state the salary currency");
        }
        if (!"GBP".equals(currency)) {
            return new Result(State.NOT_COMPARABLE, null, null,
                    "the salary is in " + currency + " and Robin does not convert currencies");
        }
        return switch (period(job.salaryPeriod())) {
            case ANNUAL -> new Result(State.COMPARABLE, min, max, "annual GBP salary as stated");
            case MONTHLY -> new Result(State.COMPARABLE, times12(min), times12(max), "monthly GBP salary × 12");
            case WEEKLY, DAILY, HOURLY -> new Result(State.NOT_COMPARABLE, null, null,
                    "the salary is paid per " + period(job.salaryPeriod()).name().toLowerCase(Locale.ROOT)
                            .replace("weekly", "week").replace("daily", "day").replace("hourly", "hour")
                            + " and Robin does not assume working hours to annualise it");
            case UNSTATED -> new Result(State.UNKNOWN, null, null, "the posting does not state the pay period");
            case UNRECOGNISED -> new Result(State.UNKNOWN, null, null,
                    "the pay period '" + job.salaryPeriod() + "' is not one Robin recognises");
        };
    }

    private static BigDecimal times12(BigDecimal v) {
        return v == null ? null : v.multiply(BigDecimal.valueOf(12));
    }
}
