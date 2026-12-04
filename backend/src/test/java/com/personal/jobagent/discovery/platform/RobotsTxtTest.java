package com.personal.jobagent.discovery.platform;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/** robots.txt as RFC 9309 defines it, for Robin's product token. */
class RobotsTxtTest {

    @Test
    void robinIsAddressedByTheProductInItsUserAgent() {
        assertThat(RobotsTxt.PRODUCT_TOKEN).isEqualTo("RobinJobAgent");
        assertThat(SafeHttpClient.USER_AGENT).startsWith(RobotsTxt.PRODUCT_TOKEN + "/");
    }

    @Test
    void groupsAddressedToOtherCrawlersNeverRestrictRobin() {
        // The shape of a large ATS's robots.txt: open to everyone, closed to named AI crawlers.
        String robots = """
                # As a condition of accessing this website, you agree to the content signals below.
                User-agent: *
                Content-Signal: search=yes,ai-train=no
                Allow: /

                User-agent: ClaudeBot
                Disallow: /

                User-agent: GPTBot
                User-agent: CCBot
                Disallow: /
                """;
        assertThat(RobotsTxt.allows(robots, "/acme/6ed76ce8-4156-4b60-b120-403538bd66cd")).isTrue();
        assertThat(RobotsTxt.allows("User-agent: other\nDisallow: /\n", "/jobs")).as("no group applies").isTrue();
    }

    @Test
    void theStarGroupAppliesWhenNoGroupNamesRobin() {
        String robots = "User-agent: *\nDisallow: /\n";
        assertThat(RobotsTxt.allows(robots, "/")).isFalse();
        assertThat(RobotsTxt.allows(robots, "/jobs/1")).isFalse();
    }

    @Test
    void robinsOwnGroupReplacesTheStarGroupEvenWhenItIsEmpty() {
        assertThat(RobotsTxt.allows("User-agent: *\nDisallow: /\n\nUser-agent: RobinJobAgent\nAllow: /jobs/\n",
                "/jobs/1")).isTrue();
        assertThat(RobotsTxt.allows("User-agent: *\nAllow: /\n\nUser-agent: robinjobagent/2.0\nDisallow: /\n",
                "/jobs/1")).as("token matched case-insensitively, version ignored").isFalse();
        assertThat(RobotsTxt.allows("User-agent: *\nDisallow: /\n\nUser-agent: RobinJobAgent\n", "/jobs/1"))
                .as("Robin's group has no rules, so nothing is disallowed").isTrue();
        assertThat(RobotsTxt.allows("User-agent: RobinJobAgentX\nDisallow: /\n", "/jobs/1"))
                .as("another product whose name merely starts the same").isTrue();
    }

    @Test
    void groupsForTheSameAgentAreCombined() {
        String robots = "User-agent: *\nDisallow: /a/\n\nUser-agent: other\nDisallow: /\n\nUser-agent: *\nDisallow: /b/\n";
        assertThat(RobotsTxt.allows(robots, "/a/1")).isFalse();
        assertThat(RobotsTxt.allows(robots, "/b/1")).isFalse();
        assertThat(RobotsTxt.allows(robots, "/c/1")).isTrue();
    }

    @Test
    void theLongestMatchingRuleDecidesAndAllowWinsATie() {
        String robots = "User-agent: *\nDisallow: /jobs/\nAllow: /jobs/open/\nDisallow: /jobs/open/internal\n";
        assertThat(RobotsTxt.allows(robots, "/jobs/closed/1")).isFalse();
        assertThat(RobotsTxt.allows(robots, "/jobs/open/1")).isTrue();
        assertThat(RobotsTxt.allows(robots, "/jobs/open/internal-1")).isFalse();
        assertThat(RobotsTxt.allows("User-agent: *\nDisallow: /jobs\nAllow: /jobs\n", "/jobs/1")).isTrue();
        assertThat(RobotsTxt.allows("User-agent: *\nDisallow: /private/\n", "/careers")).as("a path rule is not a site ban").isTrue();
    }

    @Test
    void wildcardsAndTheEndAnchorFollowTheRfc() {
        String robots = "User-agent: *\nDisallow: /*.pdf$\nDisallow: /search*sort=\nDisallow: /fish\n";
        assertThat(RobotsTxt.allows(robots, "/files/offer.pdf")).isFalse();
        assertThat(RobotsTxt.allows(robots, "/files/offer.pdf?download=1")).as("$ ends the pattern").isTrue();
        assertThat(RobotsTxt.allows(robots, "/search?q=java&sort=new")).as("the query is matched too").isFalse();
        assertThat(RobotsTxt.allows(robots, "/fishing")).isFalse();
        assertThat(RobotsTxt.allows(robots, "/Fish")).as("paths are case-sensitive").isTrue();
        assertThat(RobotsTxt.allows(robots, URI.create("https://example.org/search?sort=asc"))).isFalse();
        assertThat(RobotsTxt.allows(robots, URI.create("https://example.org"))).as("an empty path is /").isTrue();
    }

    @Test
    void emptyRulesStrayRulesAndRobotsTxtItselfRestrictNothing() {
        assertThat(RobotsTxt.allows("User-agent: *\nDisallow:\n", "/anything")).isTrue();
        assertThat(RobotsTxt.allows("Disallow: /\nUser-agent: *\nAllow: /\n", "/jobs")).as("a rule before any group").isTrue();
        assertThat(RobotsTxt.allows("User-agent: *\nDisallow: /\n", "/robots.txt")).isTrue();
        assertThat(RobotsTxt.allows("", "/jobs")).isTrue();
        assertThat(RobotsTxt.allows("<html><body>Not found</body></html>", "/jobs")).as("an HTML error page").isTrue();
        assertThat(RobotsTxt.allows("User-agent: * # everyone\r\nDisallow: /tmp/ # scratch\r\n", "/tmp/x")).isFalse();
    }

    @Test
    void aHostilePatternCannotStallTheCrawler() {
        String robots = "User-agent: *\nDisallow: /" + "a*".repeat(500) + "b\n";
        String path = "/" + "a".repeat(5_000);
        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> assertThat(RobotsTxt.allows(robots, path)).isTrue());
    }
}
