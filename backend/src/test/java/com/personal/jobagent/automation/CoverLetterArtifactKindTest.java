package com.personal.jobagent.automation;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Stage 3I Phase 9.1: approval and standing-authorisation checks verify the cover-letter artifact the package
 * actually points at. Before this, every cover letter was re-verified as the plain-text kind, so a UNIVERSAL
 * package carrying the letter's immutable PDF could never pass approve-submit or standing authorisation.
 */
class CoverLetterArtifactKindTest {

    @Test
    void thePdfArtifactIsVerifiedAsThePdfKind() {
        assertThat(ExecutionPackageService.coverLetterArtifactKind(Map.of(
                "url", "/api/v1/automation/plans/p/artifacts/cover-letter-pdf?versionId=v", "versionId", "v")))
                .isEqualTo("cover-letter-pdf");
    }

    @Test
    void thePlainTextExportAndLegacyPackagesKeepThePlainTextKind() {
        assertThat(ExecutionPackageService.coverLetterArtifactKind(Map.of(
                "url", "/api/v1/automation/plans/p/artifacts/cover-letter?versionId=v"))).isEqualTo("cover-letter");
        // Greenhouse/Workday packages and anything without a URL behave exactly as before.
        assertThat(ExecutionPackageService.coverLetterArtifactKind(Map.of("versionId", "v"))).isEqualTo("cover-letter");
        assertThat(ExecutionPackageService.coverLetterArtifactKind(null)).isEqualTo("cover-letter");
        Map<String, Object> nullUrl = new HashMap<>();
        nullUrl.put("url", null);
        assertThat(ExecutionPackageService.coverLetterArtifactKind(nullUrl)).isEqualTo("cover-letter");
        // The PDF kind is recognised only as the artifacts path segment, not as a stray substring elsewhere.
        assertThat(ExecutionPackageService.coverLetterArtifactKind(Map.of(
                "url", "/api/v1/automation/plans/p/artifacts/cover-letter?versionId=cover-letter-pdf"))).isEqualTo("cover-letter");
        assertThat(ExecutionPackageService.coverLetterArtifactKind(Map.of(
                "url", "/api/v1/automation/plans/p/artifacts/cover-letter?next=/artifacts/cover-letter-pdf?v=1"))).isEqualTo("cover-letter");
    }
}
