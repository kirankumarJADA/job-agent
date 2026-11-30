package com.personal.jobagent.automation.handoff;

import com.personal.jobagent.common.UuidV7;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

/**
 * Phase 3: Repository for candidate-controlled ATS browser handoff sessions.
 * Manages short-lived, owner-scoped security boundary handoffs with strict atomicity.
 */
@Repository
public class HandoffSessionRepository {

    private static final String SELECT_COLUMNS = """
            id, plan_id, application_id, profile_id, status, block_reason,
            target_url, handoff_token, expires_at, completed_at, cancelled_at,
            created_at, updated_at
            """;

    private final JdbcTemplate jdbcTemplate;

    public HandoffSessionRepository(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private final RowMapper<HandoffSessionRecord> rowMapper = new RowMapper<>() {
        @Override
        public HandoffSessionRecord mapRow(ResultSet rs, int rowNum) throws SQLException {
            Timestamp expiresTs = rs.getTimestamp("expires_at");
            Timestamp completedTs = rs.getTimestamp("completed_at");
            Timestamp cancelledTs = rs.getTimestamp("cancelled_at");
            Timestamp createdTs = rs.getTimestamp("created_at");
            Timestamp updatedTs = rs.getTimestamp("updated_at");

            return new HandoffSessionRecord(
                    rs.getObject("id", UUID.class),
                    rs.getObject("plan_id", UUID.class),
                    rs.getObject("application_id", UUID.class),
                    rs.getObject("profile_id", UUID.class),
                    HandoffStatus.valueOf(rs.getString("status")),
                    HandoffBlockReason.parse(rs.getString("block_reason")),
                    rs.getString("target_url"),
                    rs.getObject("handoff_token", UUID.class),
                    expiresTs != null ? expiresTs.toInstant() : null,
                    completedTs != null ? completedTs.toInstant() : null,
                    cancelledTs != null ? cancelledTs.toInstant() : null,
                    createdTs != null ? createdTs.toInstant() : null,
                    updatedTs != null ? updatedTs.toInstant() : null
            );
        }
    };

    /**
     * Creates and persists a new short-lived handoff session for an application.
     * Transaction-safe and idempotent: under concurrent initiation races, exactly one
     * PENDING session exists per plan (enforced by DB partial unique index handoff_sessions_single_pending_per_plan).
     */
    public HandoffSessionRecord createSession(UUID ownerProfileId, UUID planId, UUID applicationId,
                                              String targetUrl, HandoffBlockReason blockReason, int ttlMinutes) {
        int safeTtl = Math.max(5, Math.min(ttlMinutes, 60));

        // 1. Expire any overdue pending sessions for this plan first
        jdbcTemplate.update("""
                UPDATE automation_handoff_sessions
                SET status = 'EXPIRED', updated_at = clock_timestamp()
                WHERE plan_id = ? AND status = 'PENDING' AND expires_at <= clock_timestamp()
                """, planId);

        // 2. Idempotency check: if an active non-expired session already exists, return it
        Optional<HandoffSessionRecord> existing = findActiveByPlan(ownerProfileId, planId);
        if (existing.isPresent()) {
            return existing.get();
        }

        UUID sessionId = UuidV7.generate();
        UUID handoffToken = UUID.randomUUID();

        try {
            int rows = jdbcTemplate.update("""
                    INSERT INTO automation_handoff_sessions (
                        id, plan_id, application_id, profile_id, status, block_reason,
                        target_url, handoff_token, expires_at, created_at, updated_at
                    ) VALUES (
                        ?, ?, ?, ?, 'PENDING', ?,
                        ?, ?, clock_timestamp() + make_interval(mins => ?), clock_timestamp(), clock_timestamp()
                    )
                    ON CONFLICT (plan_id) WHERE status = 'PENDING' DO NOTHING
                    """, sessionId, planId, applicationId, ownerProfileId, blockReason.name(), targetUrl, handoffToken, safeTtl);

            if (rows == 0) {
                return findActiveByPlan(ownerProfileId, planId)
                        .orElseThrow(() -> new IllegalStateException("Handoff session race on plan " + planId));
            }

            return findById(ownerProfileId, sessionId)
                    .orElseThrow(() -> new IllegalStateException("Failed to read created handoff session " + sessionId));
        } catch (org.springframework.dao.DuplicateKeyException e) {
            // Concurrent race won by another transaction; return the winning active session
            return findActiveByPlan(ownerProfileId, planId)
                    .orElseThrow(() -> new IllegalStateException("Handoff session race on plan " + planId, e));
        }
    }

    public Optional<HandoffSessionRecord> findById(UUID ownerProfileId, UUID sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM automation_handoff_sessions WHERE id = ?";
        if (ownerProfileId != null) {
            sql += " AND profile_id = ?";
            return jdbcTemplate.query(sql, rowMapper, sessionId, ownerProfileId).stream().findFirst();
        }
        return jdbcTemplate.query(sql, rowMapper, sessionId).stream().findFirst();
    }

    public Optional<HandoffSessionRecord> findByIdAnyOwner(UUID sessionId) {
        if (sessionId == null) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS + " FROM automation_handoff_sessions WHERE id = ?";
        return jdbcTemplate.query(sql, rowMapper, sessionId).stream().findFirst();
    }

    public Optional<UUID> findProfileIdForApplication(UUID applicationId) {
        if (applicationId == null) {
            return Optional.empty();
        }
        String sql = "SELECT profile_id FROM applications WHERE id = ?";
        return jdbcTemplate.query(sql, (rs, rowNum) -> rs.getObject("profile_id", UUID.class), applicationId).stream().findFirst();
    }

    public Optional<HandoffSessionRecord> findActiveByApplication(UUID ownerProfileId, UUID applicationId) {
        if (applicationId == null) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS + """
                FROM automation_handoff_sessions
                WHERE application_id = ?
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                """;
        if (ownerProfileId != null) {
            sql += " AND profile_id = ?";
            return jdbcTemplate.query(sql, rowMapper, applicationId, ownerProfileId).stream().findFirst();
        }
        return jdbcTemplate.query(sql, rowMapper, applicationId).stream().findFirst();
    }

    public Optional<HandoffSessionRecord> findActiveByPlan(UUID ownerProfileId, UUID planId) {
        if (planId == null) {
            return Optional.empty();
        }
        String sql = "SELECT " + SELECT_COLUMNS + """
                FROM automation_handoff_sessions
                WHERE plan_id = ?
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                """;
        if (ownerProfileId != null) {
            sql += " AND profile_id = ?";
            return jdbcTemplate.query(sql, rowMapper, planId, ownerProfileId).stream().findFirst();
        }
        return jdbcTemplate.query(sql, rowMapper, planId).stream().findFirst();
    }

    /**
     * Atomically marks a handoff session completed if and only if it is PENDING and not expired.
     */
    public boolean completeSession(UUID ownerProfileId, UUID sessionId) {
        if (sessionId == null) {
            return false;
        }
        String sql = """
                UPDATE automation_handoff_sessions
                SET status = 'COMPLETED',
                    completed_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE id = ?
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                """;
        if (ownerProfileId != null) {
            sql += " AND profile_id = ?";
            return jdbcTemplate.update(sql, sessionId, ownerProfileId) == 1;
        }
        return jdbcTemplate.update(sql, sessionId) == 1;
    }

    /**
     * Atomically cancels a pending handoff session.
     */
    public boolean cancelSession(UUID ownerProfileId, UUID sessionId) {
        if (sessionId == null) {
            return false;
        }
        String sql = """
                UPDATE automation_handoff_sessions
                SET status = 'CANCELLED',
                    cancelled_at = clock_timestamp(),
                    updated_at = clock_timestamp()
                WHERE id = ?
                  AND status = 'PENDING'
                """;
        if (ownerProfileId != null) {
            sql += " AND profile_id = ?";
            return jdbcTemplate.update(sql, sessionId, ownerProfileId) == 1;
        }
        return jdbcTemplate.update(sql, sessionId) == 1;
    }

    /**
     * Drops the never-attempted submit step, and any standing-authorization marker, from a plan
     * that a CAPTCHA/MFA/login handoff paused during its approved submit pass. Every submit adapter
     * records the {@code PRE_SUBMIT_ATTEMPTING} fence before it clicks, so a plan with no fence was
     * never clicked. The entry into {@code HANDOFF_REQUIRED} already withdrew its approval
     * ({@code submit_approved=false}), so the next submit step can only come from a fresh approval
     * or standing authorization. One guarded statement: the plan must be {@code HANDOFF_REQUIRED},
     * unapproved and unfenced, otherwise nothing is written.
     *
     * @return true when the plan was in that state and its steps no longer hold a submit step
     */
    public boolean withdrawUnattemptedSubmitStep(UUID planId) {
        if (planId == null) {
            return false;
        }
        return jdbcTemplate.update("""
                UPDATE automation_plans
                SET plan = jsonb_set(plan - 'authorizationMode', '{steps}',
                        coalesce((
                            SELECT jsonb_agg(s ORDER BY ord)
                            FROM jsonb_array_elements(plan->'steps') WITH ORDINALITY AS t(s, ord)
                            WHERE s->>'type' NOT IN ('REAL_SUBMIT_CLICK', 'ASHBY_SUBMIT_CLICK',
                                                     'WORKDAY_SUBMIT_CLICK', 'UNIVERSAL_SUBMIT_CLICK', 'MOCK_SUBMIT')
                        ), '[]'::jsonb)),
                    updated_at = now()
                WHERE id = ?
                  AND status = 'HANDOFF_REQUIRED'
                  AND submit_approved = false
                  AND jsonb_typeof(plan->'steps') = 'array'
                  AND NOT EXISTS (
                      SELECT 1 FROM automation_steps st
                      WHERE st.plan_id = automation_plans.id
                        AND (st.step_key = 'pre-submit-attempting'
                             OR coalesce(st.result->>'phase', '') = 'PRE_SUBMIT_ATTEMPTING'))
                """, planId) == 1;
    }

    /**
     * Marks all overdue pending sessions as EXPIRED and returns the affected plan IDs.
     */
    public java.util.List<UUID> expireStaleSessionsAndGetPlanIds() {
        return jdbcTemplate.query("""
                UPDATE automation_handoff_sessions
                SET status = 'EXPIRED',
                    updated_at = clock_timestamp()
                WHERE status = 'PENDING'
                  AND expires_at <= clock_timestamp()
                RETURNING plan_id
                """, (rs, rowNum) -> rs.getObject("plan_id", UUID.class));
    }

    public int expireStaleSessions() {
        return expireStaleSessionsAndGetPlanIds().size();
    }

    public Optional<String> getApplicationStatus(UUID applicationId) {
        if (applicationId == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("SELECT status FROM applications WHERE id = ?",
                (rs, rowNum) -> rs.getString("status"), applicationId).stream().findFirst();
    }

    /**
     * Sets submitted_at timestamp when an application has been transitioned to APPLICATION_SUBMITTED.
     * Does NOT alter the status column itself — status transitions must strictly follow ApplicationStatusService.
     */
    public void recordSubmissionTimestamp(UUID applicationId) {
        if (applicationId == null) {
            return;
        }
        jdbcTemplate.update("""
                UPDATE applications
                SET submitted_at = COALESCE(submitted_at, clock_timestamp()),
                    updated_at = clock_timestamp()
                WHERE id = ? AND status = 'APPLICATION_SUBMITTED'
                """, applicationId);
    }
}
