package com.example.demoFde_01.crawl;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

@Service
public class SitemapDiscoveryService {

    private static final Logger log = LoggerFactory.getLogger(SitemapDiscoveryService.class);

    private static final Pattern HREF_PDF_PATTERN = Pattern.compile(
            "href\\s*=\\s*[\"']([^\"']+\\.pdf(?:\\?[^\"']*)?)[\"']",
            Pattern.CASE_INSENSITIVE
    );

    public record RobotsInfo(List<String> disallowedPaths, List<String> sitemapUrls) {
    }

    private final HttpClient httpClient;
    private final Set<String> allowedHosts;
    private final List<String> excludedPathPrefixes;
    private final String userAgent;
    private final Duration requestTimeout;

    public SitemapDiscoveryService(
            @Value("${app.crawl.target-url}") String defaultTargetUrl,
            @Value("${app.crawler.allowed-hosts:www.au.bank.in,au.bank.in}") String allowedHostsCsv,
            @Value("${app.crawler.excluded-path-prefixes:/login,/netbanking,/net-banking,/admin,/auth,/oauth,/sso,/api,/cdn-cgi}") String excludedCsv,
            @Value("${app.crawler.user-agent:Mozilla/5.0 (compatible; UDAAN-AUBank-Crawler/1.0)}") String userAgent,
            @Value("${app.crawler.connect-timeout-seconds:15}") int connectTimeoutSec,
            @Value("${app.crawler.request-timeout-seconds:20}") int requestTimeoutSec
    ) {
        this.allowedHosts = new HashSet<>(Arrays.stream(allowedHostsCsv.split(","))
                .map(String::trim)
                .map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> !s.isBlank())
                .collect(java.util.stream.Collectors.toSet()));
        try {
            String defaultHost = URI.create(defaultTargetUrl.trim()).getHost();
            if (defaultHost != null && !defaultHost.isBlank()) {
                this.allowedHosts.add(defaultHost.toLowerCase(Locale.ROOT));
            }
        } catch (Exception ignored) {
            log.warn("Invalid configured crawl target URL: {}", defaultTargetUrl);
        }
        this.excludedPathPrefixes = Arrays.stream(excludedCsv.split(","))
                .map(String::trim)
                .map(s -> s.toLowerCase(Locale.ROOT))
                .filter(s -> !s.isBlank())
                .toList();
        this.userAgent = userAgent.trim();
        this.requestTimeout = Duration.ofSeconds(requestTimeoutSec);
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NORMAL)
                .connectTimeout(Duration.ofSeconds(connectTimeoutSec))
                .build();
    }

    public List<DiscoveredUrl> discoverUrls(String targetUrl) {
        return discoverUrls(targetUrl, fetchRobotsInfo(targetUrl));
    }

    public List<DiscoveredUrl> discoverUrls(String targetUrl, RobotsInfo robots) {
        String normalizedTargetUrl = targetUrl == null ? "" : targetUrl.trim();
        if (normalizedTargetUrl.isBlank()) {
            return List.of();
        }

        List<String> disallowedPrefixes = robots.disallowedPaths();
        try {
            String targetHost = URI.create(normalizedTargetUrl).getHost();
            if (targetHost == null || targetHost.isBlank() || !allowedHosts.contains(targetHost.toLowerCase(Locale.ROOT))) {
                return List.of();
            }
        } catch (Exception ignored) {
            return List.of();
        }

        Set<String> sitemapsToCrawl = new LinkedHashSet<>();
        if (!robots.sitemapUrls().isEmpty()) {
            sitemapsToCrawl.addAll(robots.sitemapUrls());
        } else {
            sitemapsToCrawl.add(normalizedTargetUrl);
        }

        log.info("Starting sitemap discovery from {} (robots disallowed: {})", sitemapsToCrawl, disallowedPrefixes);

        Set<String> visitedSitemaps = new HashSet<>();
        Set<String> candidateUrls = new LinkedHashSet<>();

        for (String sitemap : sitemapsToCrawl) {
            parseSitemapRecursive(sitemap, visitedSitemaps, candidateUrls);
        }

        log.info("Raw candidate URLs collected from sitemaps: {}", candidateUrls.size());

        List<DiscoveredUrl> discovered = new ArrayList<>();
        Set<String> seenFinalUrls = new HashSet<>();

        for (String rawUrl : candidateUrls) {
            if (!isAllowedCandidate(rawUrl, disallowedPrefixes)) {
                continue;
            }
            DiscoveredUrl resolved = resolveRedirect(rawUrl);
            if (resolved != null
                    && isAllowedCandidate(resolved.finalUrl(), disallowedPrefixes)
                    && seenFinalUrls.add(resolved.finalUrl())) {
                discovered.add(resolved);
            }
        }
        if (discovered.isEmpty() && isAllowedCandidate(normalizedTargetUrl, disallowedPrefixes)) {
            DiscoveredUrl resolved = resolveRedirect(normalizedTargetUrl);
            if (resolved != null) {
                discovered.add(resolved);
            }
        }
        log.info("Allowed resolved URLs ready to crawl: {}", discovered.size());
        return discovered;
    }

    public List<DiscoveredUrl> collectPdfLinksFromHtml(String pageUrl, String html, List<String> disallowedPrefixes) {
        List<DiscoveredUrl> pdfs = new ArrayList<>();
        if (html == null || html.isBlank()) {
            return pdfs;
        }
        Matcher matcher = HREF_PDF_PATTERN.matcher(html);
        while (matcher.find()) {
            String href = matcher.group(1).trim();
            String absoluteUrl = resolveRelativeUrl(pageUrl, href);
            if (absoluteUrl != null && isAllowedCandidate(absoluteUrl, disallowedPrefixes)) {
                DiscoveredUrl resolved = resolveRedirect(absoluteUrl);
                if (resolved != null && isAllowedCandidate(resolved.finalUrl(), disallowedPrefixes)) {
                    pdfs.add(new DiscoveredUrl(absoluteUrl, resolved.finalUrl(), "pdf"));
                }
            }
        }
        return pdfs;
    }

    public boolean isConfiguredTarget(String targetUrl) {
        return isAllowedCandidate(targetUrl, List.of());
    }

    public RobotsInfo fetchRobotsInfo(String anySiteUrl) {
        List<String> disallowed = new ArrayList<>();
        List<String> sitemaps = new ArrayList<>();
        try {
            URI base = URI.create(anySiteUrl);
            String robotsUrl = base.getScheme() + "://" + base.getHost()
                    + (base.getPort() > 0 ? ":" + base.getPort() : "") + "/robots.txt";

            HttpRequest request = HttpRequest.newBuilder(URI.create(robotsUrl))
                    .header("User-Agent", userAgent)
                    .timeout(requestTimeout)
                    .GET()
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            log.info("Fetched {} -> HTTP {}", robotsUrl, response.statusCode());

            if (response.statusCode() >= 200 && response.statusCode() < 300) {
                boolean appliesToUs = false;
                for (String line : response.body().split("\\R")) {
                    String cleaned = line.split("#", 2)[0].trim();
                    if (cleaned.isEmpty()) {
                        continue;
                    }
                    int colon = cleaned.indexOf(':');
                    if (colon <= 0) {
                        continue;
                    }
                    String directive = cleaned.substring(0, colon).trim().toLowerCase(Locale.ROOT);
                    String value = cleaned.substring(colon + 1).trim();

                    if ("user-agent".equals(directive)) {
                        appliesToUs = "*".equals(value)
                                || value.equalsIgnoreCase("UDAAN-AUBank-Crawler")
                                || value.equalsIgnoreCase(userAgent);
                    } else if ("disallow".equals(directive) && appliesToUs && !value.isEmpty()) {
                        disallowed.add(value.toLowerCase(Locale.ROOT));
                    } else if ("sitemap".equals(directive) && !value.isEmpty()) {
                        sitemaps.add(value);
                    }
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to fetch robots.txt: {}", ex.getMessage());
        }
        return new RobotsInfo(disallowed, sitemaps);
    }

    private void parseSitemapRecursive(String sitemapUrl, Set<String> visitedSitemaps, Set<String> outUrls) {
        if (!visitedSitemaps.add(sitemapUrl)) {
            return;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(sitemapUrl))
                    .header("User-Agent", userAgent)
                    .header("Accept", "application/xml,text/xml,*/*")
                    .timeout(requestTimeout)
                    .GET()
                    .build();

            HttpResponse<byte[]> response = httpClient.send(request, HttpResponse.BodyHandlers.ofByteArray());
            log.info("Fetched sitemap {} -> HTTP {} ({} bytes)", sitemapUrl, response.statusCode(), response.body().length);

            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return;
            }

            byte[] rawBytes = response.body();
            InputStream xmlStream = isGzipped(sitemapUrl, rawBytes)
                    ? new GZIPInputStream(new ByteArrayInputStream(rawBytes))
                    : new ByteArrayInputStream(rawBytes);

            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setExpandEntityReferences(false);

            DocumentBuilder builder = factory.newDocumentBuilder();
            Document doc = builder.parse(xmlStream);

            NodeList sitemapLocs = doc.getElementsByTagName("sitemap");
            if (sitemapLocs.getLength() > 0) {
                for (int i = 0; i < sitemapLocs.getLength(); i++) {
                    NodeList locs = sitemapLocs.item(i).getChildNodes();
                    for (int j = 0; j < locs.getLength(); j++) {
                        if ("loc".equalsIgnoreCase(locs.item(j).getNodeName())) {
                            String childSitemap = locs.item(j).getTextContent().trim();
                            if (!childSitemap.isBlank()) {
                                parseSitemapRecursive(childSitemap, visitedSitemaps, outUrls);
                            }
                        }
                    }
                }
            }

            NodeList urlLocs = doc.getElementsByTagName("loc");
            for (int i = 0; i < urlLocs.getLength(); i++) {
                String locText = urlLocs.item(i).getTextContent().trim();
                String lower = locText.toLowerCase(Locale.ROOT);
                if (!locText.isBlank() && !lower.endsWith(".xml") && !lower.endsWith(".xml.gz")) {
                    outUrls.add(locText);
                }
            }
        } catch (Exception ex) {
            log.warn("Failed to parse sitemap {}: {}", sitemapUrl, ex.getMessage());
        }
    }

    private boolean isGzipped(String url, byte[] bytes) {
        if (url.toLowerCase(Locale.ROOT).endsWith(".gz")) {
            return true;
        }
        return bytes != null && bytes.length >= 2
                && (bytes[0] == (byte) 0x1f) && (bytes[1] == (byte) 0x8b);
    }

    public boolean isAllowedCandidate(String rawUrl, List<String> disallowedPrefixes) {
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            if (!"http".equals(scheme) && !"https".equals(scheme)) {
                return false;
            }
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            if (!allowedHosts.contains(host)) {
                return false;
            }
            String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty())
                    ? "/"
                    : uri.getRawPath().toLowerCase(Locale.ROOT);

            for (String excluded : excludedPathPrefixes) {
                if (path.startsWith(excluded)) {
                    return false;
                }
            }
            if (disallowedPrefixes != null) {
                for (String disallowed : disallowedPrefixes) {
                    if ("/".equals(disallowed)) {
                        return false;
                    }
                    if (!disallowed.isEmpty() && path.startsWith(disallowed)) {
                        return false;
                    }
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private DiscoveredUrl resolveRedirect(String url) {
        try {
            HttpRequest headReq = HttpRequest.newBuilder(URI.create(url))
                    .header("User-Agent", userAgent)
                    .timeout(requestTimeout)
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .build();

            HttpResponse<Void> headResp = httpClient.send(headReq, HttpResponse.BodyHandlers.discarding());
            String finalUrl = headResp.uri().toString();
            String contentType = detectContentType(finalUrl, headResp.headers().firstValue("Content-Type").orElse(""));
            return new DiscoveredUrl(url, finalUrl, contentType);
        } catch (Exception e) {
            return new DiscoveredUrl(url, url, detectContentType(url, ""));
        }
    }

    private String detectContentType(String url, String headerContentType) {
        String lowerHeader = headerContentType.toLowerCase(Locale.ROOT);
        String lowerUrl = url.toLowerCase(Locale.ROOT);
        if (lowerHeader.contains("application/pdf") || lowerUrl.endsWith(".pdf")) {
            return "pdf";
        }
        return "page";
    }

    private String resolveRelativeUrl(String baseUrl, String href) {
        try {
            return URI.create(baseUrl).resolve(href).toString();
        } catch (Exception e) {
            return null;
        }
    }
}
