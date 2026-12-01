package com.personal.jobagent.jobs;

import com.personal.jobagent.common.MaintenanceModeService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * {@code app.seed.uk-jobs.enabled=false} must bind {@link JobSeedService#seedRealUkJobs()} itself,
 * not only the startup path: {@code POST /api/v1/jobs/seed-uk} calls the method directly, and
 * before this gate existed it seeded real-employer postings with the flag off.
 */
class JobSeedServiceFlagGateTest {

    private final JdbcTemplate db = mock(JdbcTemplate.class);

    @Test
    @DisplayName("flag off: an on-demand seed is refused before any database access")
    void onDemandSeedIsRefusedWhenFlagIsOff() {
        JobSeedService service = new JobSeedService(db, new MaintenanceModeService(false));
        ReflectionTestUtils.setField(service, "seedEnabled", false); // @Value field: injected by Spring only

        assertThatThrownBy(service::seedRealUkJobs)
                .isInstanceOf(JobSeedService.SeedingDisabledException.class)
                .hasMessageContaining("app.seed.uk-jobs.enabled=false");

        verifyNoInteractions(db);
    }

    @Test
    @DisplayName("flag off: startup seeding still performs no database access")
    void startupSeedIsSkippedWhenFlagIsOff() {
        JobSeedService service = new JobSeedService(db, new MaintenanceModeService(false));
        ReflectionTestUtils.setField(service, "seedEnabled", false);

        service.onStartup();

        verifyNoInteractions(db);
    }
}
