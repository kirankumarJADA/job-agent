package com.personal.jobagent.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.personal.jobagent.discovery.platform.JobIdentity;
import com.personal.jobagent.discovery.platform.Normalize;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class DiscoveryExtractionParser {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern TITLE = Pattern.compile("<title[^>]*>(.*?)</title>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern OG_TITLE = Pattern.compile("<meta[^>]+(?:property|name)=[\\\"'](?:og:title|title)[\\\"'][^>]+content=[\\\"'](.*?)[\\\"']", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern DESCRIPTION = Pattern.compile("<meta[^>]+(?:name|property)=[\\\"'](?:description|og:description)[\\\"'][^>]+content=[\\\"'](.*?)[\\\"']", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern CANONICAL = Pattern.compile("<link[^>]+rel=[\\\"']canonical[\\\"'][^>]+href=[\\\"'](.*?)[\\\"']", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern JSON_LD = Pattern.compile("<script[^>]+type=[\\\"']application/ld\\+json[\\\"'][^>]*>(.*?)</script>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Pattern LINK = Pattern.compile("<a[^>]+href=[\\\"']([^\\\"']+)[\\\"'][^>]*>(.*?)</a>", Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    private static final Set<String> GENERIC_EMPLOYER_KEYS = Set.of(
            "greenhouse", "greenhouse software", "careers", "jobs", "job board", "apply", "application", "unknown", "hiring");

    private DiscoveryExtractionParser() {}

    static ScraperProvider.ExtractedJob fromHtml(String html, String requestedUrl, String provider, double confidence) {
        String title = first(OG_TITLE, html, 1);
        if (blank(title)) title = first(TITLE, html, 1);
        String description = first(DESCRIPTION, html, 1);
        JsonNode structured = firstJobPosting(html);
        if (structured != null) {
            title = text(structured, "title", title);
            description = text(structured, "description", description);
        }
        if (blank(title)) return null;
        String canonical = first(CANONICAL, html, 1);
        if (blank(canonical)) canonical = requestedUrl;
        String body = clean(blank(description) ? html : description);
        String company = structured == null ? null : company(structured);
        String location = structured == null ? null : location(structured);
        String application = structured == null ? canonical : text(structured, "url", canonical);
        String id = structured == null ? null : text(structured, "identifier", null);
        Instant postedAt = structured == null ? null : date(structured);

        if (structured == null) {
            GreenhouseEvidence gh = extractGreenhouseEvidence(html, requestedUrl, canonical);
            if (gh != null) {
                if (gh.title() != null) title = gh.title();
                if (gh.company() != null) company = gh.company();
                if (gh.location() != null) location = gh.location();
                if (gh.description() != null) body = gh.description();
                if (gh.postedAt() != null) postedAt = gh.postedAt();
                if (gh.canonicalUrl() != null) {
                    canonical = gh.canonicalUrl();
                    application = gh.canonicalUrl();
                }
                if (gh.jobId() != null) id = gh.jobId();
            }
        }

        String hash = sha256(clean(title) + "\n" + body + "\n" + Objects.toString(company, "") + "\n" + Objects.toString(location, ""));
        return new ScraperProvider.ExtractedJob(clean(title), cleanNullable(company), cleanNullable(location), null,
                null, structured == null ? null : text(structured, "employmentType", null), body, skills(body),
                application, canonical, postedAt, cleanNullable(id), hash,
                confidence, Map.of("provider", provider, "canonicalUrl", canonical));
    }

    static ScraperProvider.ExtractedJob fromMarkdown(String markdown, String requestedUrl, String provider, double confidence, JsonNode data) {
        String title = data == null ? null : text(data, "title", null);
        if (blank(title)) title = markdown.lines().map(String::trim).filter(s -> s.startsWith("#")).findFirst().orElse(null);
        if (blank(title)) title = firstNonBlank(markdown.lines().map(String::trim).toList());
        if (blank(title)) return null;
        String description = data == null ? markdown : text(data, "description", markdown);
        String application = data == null ? requestedUrl : text(data, "application_url", requestedUrl);
        String source = data == null ? requestedUrl : text(data, "source_url", requestedUrl);
        String company = data == null ? null : text(data, "company", null);
        String location = data == null ? null : text(data, "location", null);
        String id = data == null ? null : text(data, "external_job_id", null);
        String cleanTitle = clean(title), body = clean(description);
        return new ScraperProvider.ExtractedJob(cleanTitle, cleanNullable(company), cleanNullable(location),
                data == null ? null : text(data, "remote_type", null), data == null ? null : text(data, "salary", null),
                data == null ? null : text(data, "employment_type", null), body, skills(body), application, source,
                data == null ? null : date(data), id, sha256(cleanTitle + "\n" + body), confidence,
                Map.of("provider", provider));
    }

    static List<String> links(String html) {
        List<String> result = new ArrayList<>(); Matcher matcher = LINK.matcher(html);
        while (matcher.find()) { String href = clean(matcher.group(1)); if (!href.isBlank()) result.add(href); }
        return result;
    }

    static String canonical(String html, String fallback) { String value = first(CANONICAL, html, 1); return blank(value) ? fallback : value.trim(); }
    static String clean(String value) { return value == null ? "" : value.replaceAll("<[^>]+>", " ").replaceAll("&(?:amp|lt|gt|quot|#39);", " ").replaceAll("\\s+", " ").trim(); }
    static String sha256(String value) { try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); } catch (Exception e) { throw new IllegalStateException(e); } }

    private record GreenhouseEvidence(String title, String company, String location, String description,
                                      Instant postedAt, String canonicalUrl, String jobId) {}

    private static GreenhouseEvidence extractGreenhouseEvidence(String html, String requestedUrl, String canonical) {
        String requestedAts = greenhouseAtsKey(requestedUrl);
        String canonicalAts = greenhouseAtsKey(canonical);
        Document doc = Jsoup.parse(html, requestedUrl != null ? requestedUrl : "https://job-boards.greenhouse.io/");
        String ogUrl = cleanNullable(attrContent(doc, "meta[property=og:url]", "meta[name=og:url]"));
        String ogUrlAts = greenhouseAtsKey(ogUrl);

        String pageAts = requestedAts != null ? requestedAts : (ogUrlAts != null ? ogUrlAts : canonicalAts);
        if (pageAts == null) return null;
        if ((canonicalAts != null && !canonicalAts.equals(pageAts))
                || (ogUrlAts != null && !ogUrlAts.equals(pageAts))) {
            return null;
        }

        String ogTitle = cleanNullable(attrContent(doc, "meta[property=og:title]", "meta[name=title]"));
        String h1Title = cleanNullable(firstElementText(doc, "h1"));
        String docTitle = cleanNullable(doc.title());

        String remixTitle = null;
        String remixCompany = null;
        String remixLocation = null;
        String remixDescription = null;
        Instant remixPostedAt = null;
        String remixPublicUrl = null;

        JsonNode remixJobPost = extractGreenhouseRemixJobPost(doc);
        if (remixJobPost != null) {
            remixPublicUrl = Normalize.httpUrlOrNull(text(remixJobPost, "public_url", null));
            String remixAts = greenhouseAtsKey(remixPublicUrl);
            if (remixPublicUrl != null && (remixAts == null || !remixAts.equals(pageAts))) {
                return null;
            }
            remixTitle = cleanNullable(text(remixJobPost, "title", null));
            if (remixTitle != null && (ogTitle != null || h1Title != null)) {
                boolean matchesOg = ogTitle != null && equalsNormalized(remixTitle, ogTitle);
                boolean matchesH1 = h1Title != null && equalsNormalized(remixTitle, h1Title);
                if (!matchesOg && !matchesH1) return null;
            }
            remixCompany = validEmployerOrNull(text(remixJobPost, "company_name", null));
            remixLocation = cleanNullable(text(remixJobPost, "job_post_location", null));
            String rawContent = text(remixJobPost, "content", null);
            if (rawContent != null) {
                remixDescription = cleanNullable(Jsoup.parse(rawContent).text());
            }
            String published = text(remixJobPost, "published_at", null);
            if (published != null) {
                try {
                    remixPostedAt = OffsetDateTime.parse(published).toInstant();
                } catch (Exception ignored) {
                }
            }
        }

        String domCompanyRaw = cleanNullable(firstElementText(doc, ".company-name"));
        if (domCompanyRaw != null) {
            domCompanyRaw = domCompanyRaw.replaceFirst("(?i)^at\\s+", "").trim();
        }
        String domCompany = validEmployerOrNull(domCompanyRaw);
        String titleCompany = validEmployerOrNull(extractTitleEmployer(docTitle, ogTitle, h1Title));

        String resolvedCompany = resolveAgreedEmployer(remixCompany, domCompany, titleCompany);
        String resolvedUrl = preferHttpsMatchingAts(pageAts, remixPublicUrl, ogUrl, requestedUrl, canonical);
        String resolvedTitle = remixTitle != null ? remixTitle : (ogTitle != null ? ogTitle : h1Title);
        String jobId = pageAts.substring(pageAts.lastIndexOf(':') + 1);

        if (resolvedCompany == null && resolvedUrl == null) return null;
        return new GreenhouseEvidence(resolvedTitle, resolvedCompany, remixLocation, remixDescription,
                remixPostedAt, resolvedUrl, jobId);
    }

    private static String greenhouseAtsKey(String url) {
        String ats = JobIdentity.atsKey(url);
        return ats != null && ats.startsWith("greenhouse:") ? ats : null;
    }

    private static String preferHttpsMatchingAts(String expectedAts, String... candidates) {
        String httpFallback = null;
        for (String candidate : candidates) {
            String normalized = Normalize.httpUrlOrNull(candidate);
            if (normalized == null) continue;
            if (!expectedAts.equals(greenhouseAtsKey(normalized))) continue;
            if (normalized.startsWith("https://")) return normalized;
            if (httpFallback == null) httpFallback = normalized;
        }
        return httpFallback;
    }

    private static JsonNode extractGreenhouseRemixJobPost(Document doc) {
        for (Element script : doc.select("script")) {
            String data = script.data();
            if (data == null || !data.contains("window.__remixContext")) continue;
            String jsonText = extractAssignedJsonObject(data, "window.__remixContext");
            if (jsonText == null) continue;
            try {
                JsonNode root = JSON.readTree(jsonText);
                JsonNode loaderData = root.path("state").path("loaderData");
                if (!loaderData.isObject()) continue;
                var fields = loaderData.fields();
                while (fields.hasNext()) {
                    JsonNode routeData = fields.next().getValue();
                    if (routeData != null && routeData.isObject() && routeData.has("jobPost") && routeData.get("jobPost").isObject()) {
                        return routeData.get("jobPost");
                    }
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String extractAssignedJsonObject(String script, String symbol) {
        int idx = script.indexOf(symbol);
        if (idx < 0) return null;
        int start = script.indexOf('{', idx + symbol.length());
        if (start < 0) return null;
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = start; i < script.length(); i++) {
            char c = script.charAt(i);
            if (escaped) {
                escaped = false;
                continue;
            }
            if (inString) {
                if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
                continue;
            }
            if (c == '"') inString = true;
            else if (c == '{') depth++;
            else if (c == '}') {
                depth--;
                if (depth == 0) return script.substring(start, i + 1);
            }
        }
        return null;
    }

    private static String extractTitleEmployer(String docTitle, String ogTitle, String h1Title) {
        if (docTitle == null || (ogTitle == null && h1Title == null)) return null;
        String stripped = docTitle.replaceFirst("(?i)^job\\s+application\\s+for\\s+", "").strip();
        for (String role : List.of(ogTitle == null ? "" : ogTitle, h1Title == null ? "" : h1Title)) {
            if (role.isBlank()) continue;
            String normalizedRole = role.strip().replaceAll("\\s+", " ");
            String normalizedStripped = stripped.replaceAll("\\s+", " ");
            if (normalizedStripped.length() > normalizedRole.length() + 4
                    && normalizedStripped.regionMatches(true, 0, normalizedRole, 0, normalizedRole.length())) {
                String tail = normalizedStripped.substring(normalizedRole.length()).strip();
                if (tail.regionMatches(true, 0, "at ", 0, 3)) {
                    String candidate = tail.substring(3).strip();
                    if (!candidate.isBlank()) return candidate;
                }
            }
        }
        return null;
    }

    private static String validEmployerOrNull(String candidate) {
        String cleaned = cleanNullable(candidate);
        if (cleaned == null) return null;
        String key = JobIdentity.employerKey(cleaned);
        if (key == null || GENERIC_EMPLOYER_KEYS.contains(key)) return null;
        boolean hasLetter = cleaned.codePoints().anyMatch(Character::isLetter);
        return hasLetter ? cleaned : null;
    }

    private static String resolveAgreedEmployer(String... candidates) {
        String chosen = null;
        String chosenKey = null;
        for (String candidate : candidates) {
            if (candidate == null) continue;
            String key = JobIdentity.employerKey(candidate);
            if (key == null) continue;
            if (chosen == null) {
                chosen = candidate;
                chosenKey = key;
            } else if (!chosenKey.equals(key)) {
                return null;
            }
        }
        return chosen;
    }

    private static String attrContent(Document doc, String... selectors) {
        for (String sel : selectors) {
            Element el = doc.selectFirst(sel);
            if (el != null) {
                String v = el.attr("content");
                if (v != null && !v.isBlank()) return v;
            }
        }
        return null;
    }

    private static String firstElementText(Document doc, String selector) {
        Element el = doc.selectFirst(selector);
        return el == null ? null : el.text();
    }

    private static boolean equalsNormalized(String a, String b) {
        return a != null && b != null && a.strip().replaceAll("\\s+", " ")
                .equalsIgnoreCase(b.strip().replaceAll("\\s+", " "));
    }

    private static JsonNode firstJobPosting(String html) {
        // JSON-LD is parsed only when it is a valid object; malformed page scripts are ignored safely.
        for (String script : matches(JSON_LD, html)) try { JsonNode node = new com.fasterxml.jackson.databind.ObjectMapper().readTree(script.trim()); if (node.isArray()) for (JsonNode n : node) if ("JobPosting".equalsIgnoreCase(n.path("@type").asText())) return n; if ("JobPosting".equalsIgnoreCase(node.path("@type").asText())) return node; } catch (Exception ignored) {}
        return null;
    }
    private static String company(JsonNode n) { JsonNode c=n.path("hiringOrganization"); return c.isObject()?c.path("name").asText(null):c.asText(null); }
    private static String location(JsonNode n) { JsonNode l=n.path("jobLocation"); if(l.isArray()&&l.size()>0)l=l.get(0); JsonNode a=l.path("address"); return a.isObject()?String.join(", ", Arrays.asList(a.path("addressLocality").asText(""),a.path("addressRegion").asText(""),a.path("addressCountry").asText("" )).stream().filter(s->!s.isBlank()).toList()):l.asText(null); }
    private static Instant date(JsonNode n) { try { String s=text(n,"datePosted",null); return s==null?null:Instant.parse(s); } catch(Exception e){ return null; } }
    private static List<String> skills(String body) { List<String> found=new ArrayList<>(); for(String skill:List.of("Java","Python","JavaScript","TypeScript","React","Spring","SQL","AWS","Docker","Kubernetes")) if(body.toLowerCase(Locale.ROOT).contains(skill.toLowerCase(Locale.ROOT))) found.add(skill); return found; }
    private static String text(JsonNode n,String key,String fallback) { JsonNode v=n==null?null:n.path(key); return v==null||v.isMissingNode()||v.isNull()||v.asText().isBlank()?fallback:v.asText(); }
    private static String first(Pattern p,String text,int group) { Matcher m=p.matcher(text); return m.find()?m.group(group):null; }
    private static List<String> matches(Pattern p,String text) { List<String> out=new ArrayList<>(); Matcher m=p.matcher(text); while(m.find())out.add(m.group(1)); return out; }
    private static String firstNonBlank(List<String> lines) { return lines.stream().filter(s->!s.isBlank()).findFirst().orElse(null); }
    private static boolean blank(String s){return s==null||s.isBlank();}
    private static String cleanNullable(String s){String c=clean(s);return c.isBlank()?null:c;}
}
