package com.personal.jobagent.discovery.platform;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Reads a robots.txt the way RFC 9309 defines it, for Robin's own crawler.
 *
 * <p>Exactly one set of rules applies: the groups whose user-agent names Robin's product token
 * ({@link #PRODUCT_TOKEN}, the product in {@link SafeHttpClient#USER_AGENT}), or, when no group names it, the
 * {@code *} groups. A group addressed only to other crawlers never restricts Robin. Within the rules that apply, the
 * longest matching pattern decides, and Allow wins a tie with Disallow. {@code *} matches any run of characters and a
 * final {@code $} anchors the end of the path. An empty rule restricts nothing, and {@code /robots.txt} itself is
 * always allowed.
 *
 * <p>What to do when robots.txt cannot be read is each caller's decision; this class only reads one that was.
 */
public final class RobotsTxt {

    /** The product token robots.txt groups address Robin by. */
    public static final String PRODUCT_TOKEN =
            SafeHttpClient.USER_AGENT.substring(0, SafeHttpClient.USER_AGENT.indexOf('/'));

    private record Rule(boolean allow, String pattern) { }

    private RobotsTxt() { }

    /** Whether Robin may fetch {@code uri} under these rules. */
    public static boolean allows(String robots, URI uri) {
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        return allows(robots, uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery());
    }

    /** Whether Robin may fetch {@code pathAndQuery}, a path with an optional {@code ?query}, under these rules. */
    public static boolean allows(String robots, String pathAndQuery) {
        String target = pathAndQuery == null || pathAndQuery.isEmpty() ? "/" : pathAndQuery;
        if (robots == null || target.equals("/robots.txt")) return true;

        List<Rule> own = new ArrayList<>(), anyone = new ArrayList<>();
        boolean ownGroupSeen = false, anyoneGroupSeen = false;
        boolean groupIsOwn = false, groupIsAnyone = false, groupHasRules = false;
        for (String raw : robots.split("\r\n|\r|\n")) {
            int comment = raw.indexOf('#');
            String line = (comment < 0 ? raw : raw.substring(0, comment)).strip();
            int colon = line.indexOf(':');
            if (colon < 0) continue;
            String key = line.substring(0, colon).strip().toLowerCase(Locale.ROOT);
            String value = line.substring(colon + 1).strip();
            if (key.equals("user-agent")) {
                if (groupHasRules) {
                    // A user-agent line after rules starts the next group.
                    groupIsOwn = groupIsAnyone = groupHasRules = false;
                }
                if (value.equals("*")) {
                    groupIsAnyone = anyoneGroupSeen = true;
                } else if (productToken(value).equalsIgnoreCase(PRODUCT_TOKEN)) {
                    groupIsOwn = ownGroupSeen = true;
                }
            } else if (key.equals("allow") || key.equals("disallow")) {
                groupHasRules = true;
                if (value.isEmpty()) continue;
                Rule rule = new Rule(key.equals("allow"), value);
                if (groupIsOwn) own.add(rule);
                if (groupIsAnyone) anyone.add(rule);
            }
            // Any other line (Sitemap, Crawl-delay, Content-Signal, …) neither ends a group nor restricts.
        }

        List<Rule> rules = ownGroupSeen ? own : anyoneGroupSeen ? anyone : List.of();
        int longest = -1;
        boolean allowed = true;
        for (Rule rule : rules) {
            if (!matches(rule.pattern(), target)) continue;
            int length = rule.pattern().length();
            if (length > longest) {
                longest = length;
                allowed = rule.allow();
            } else if (length == longest && rule.allow()) {
                allowed = true;
            }
        }
        return allowed;
    }

    /** The product token of a user-agent value: its leading letters, hyphens and underscores (RFC 9309, 2.2.1). */
    private static String productToken(String value) {
        int end = 0;
        while (end < value.length()) {
            char c = value.charAt(end);
            if (!(Character.isLetter(c) || c == '-' || c == '_')) break;
            end++;
        }
        return value.substring(0, end);
    }

    /**
     * Whether {@code pattern} matches {@code target} from its start: {@code *} is any run of characters and a final
     * {@code $} requires the match to reach the end. Matching backtracks only to the last {@code *}, so a hostile
     * pattern costs at most pattern length times target length steps, never exponential time.
     */
    static boolean matches(String pattern, String target) {
        boolean anchored = pattern.endsWith("$");
        String p = (anchored ? pattern.substring(0, pattern.length() - 1) : pattern) + (anchored ? "" : "*");
        int t = 0, q = 0, star = -1, resume = 0;
        while (t < target.length()) {
            if (q < p.length() && p.charAt(q) == '*') {
                star = q++;
                resume = t;
            } else if (q < p.length() && p.charAt(q) == target.charAt(t)) {
                q++;
                t++;
            } else if (star >= 0) {
                q = star + 1;
                t = ++resume;
            } else {
                return false;
            }
        }
        while (q < p.length() && p.charAt(q) == '*') q++;
        return q == p.length();
    }
}
