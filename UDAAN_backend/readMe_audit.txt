UDAAN Crawl Package Audit Report
================================

Project: UDAAN_backend
Application: DemoFde01Application
Audit scope:
  - src/main/java/com/example/demoFde_01/crawl/*.java
  - src/main/resources/application.properties

The crawl package contains 12 Java files. All 12 use the package declaration
com.example.demoFde_01.crawl and fit beneath the component-scan package of
DemoFde01Application.

Compilation note
----------------

The source was statically checked for package declarations, imports,
constructor wiring, method references, and configuration references. Maven and
Java were not available in the execution environment, so a real compile/test
run could not be performed.


1. Per-file audit
-----------------

AdminCrawlController.java
  Responsibility:
    Provides authenticated admin refresh and status endpoints under
    /api/admin/crawl.
  Wiring:
    Delegates crawl execution to CrawlJobManager and reads failed records from
    CrawlTrackingRepository.
  Status:
    Fits the package and dependencies. The refresh endpoint supports an
    optional URL override and validates it against the configured host list.

CrawlController.java
  Responsibility:
    Provides POST /api/crawl/run for manually starting a crawl.
  Wiring:
    Resolves the default URL or request override, validates the admin key and
    configured host, then delegates to CrawlJobManager.
  Status:
    Fits the package. The endpoint is now authenticated and no longer permits
    arbitrary URL crawling.

CrawlJobManager.java
  Responsibility:
    Coordinates startup, scheduled, synchronous, and asynchronous crawl runs.
    Prevents overlapping runs and stores the last result/error.
  Wiring:
    Calls CrawlOrchestratorService.runCrawl(targetUrl).
  Status:
    Fits the package. lastSuccessfulRunAt is updated only when the crawl has
    no failed URLs.

CrawlOrchestratorService.java
  Responsibility:
    Coordinates robots handling, sitemap discovery, extraction, deduplication,
    knowledge-base ingestion, tracking, conflict detection, and removal.
  Wiring:
    Uses SitemapDiscoveryService, ContentExtractorService,
    KnowledgeBaseService, and CrawlTrackingRepository.
  Status:
    Fits the package. The target URL is passed into runCrawl(targetUrl).
    Removal now compares active records with the complete discovered URL set,
    rather than only URLs processed before max-pages-per-run.

CrawlTrackingRepository.java
  Responsibility:
    Creates and accesses the H2 crawl_records table and persists crawl state.
  Wiring:
    Uses JdbcTemplate and maps rows to CrawlRecord.
  Status:
    Fits the package. The update-then-insert upsert is safe under the current
    single-run lock, although it is not a general concurrent upsert.

CrawlRecord.java
  Responsibility:
    Immutable persistence model for one crawled URL.
  Status:
    Fits the package. No issues found.

CrawlRunResult.java
  Responsibility:
    Immutable summary of a crawl run, including counts, failures, and conflict
    warnings.
  Status:
    Fits the package. No issues found.

CrawlStatus.java
  Responsibility:
    Defines OK, DUPLICATE, REMOVED, and FAILED crawl states.
  Status:
    Fits the package. No issues found.

DiscoveredUrl.java
  Responsibility:
    Carries the discovered URL, redirect-resolved URL, and content type.
  Status:
    Fits the package. No issues found.

ExtractedContent.java
  Responsibility:
    Carries extracted source URL, title, content type, text, discovered PDF
    links, success state, and error details.
  Status:
    Fits the package. The failed factory method uses the source URL as a
    fallback title, which is valid behavior.

ContentExtractorService.java
  Responsibility:
    Fetches pages and PDFs, applies retry/backoff and rate limiting, extracts
    readable content, and discovers PDF links in HTML.
  Wiring:
    Uses SitemapDiscoveryService for PDF-link discovery.
  Status:
    Fits the package. HTML charset detection now honors the response charset
    and defaults to UTF-8.

SitemapDiscoveryService.java
  Responsibility:
    Fetches robots.txt, reads sitemap directives, recursively parses XML and
    gzipped sitemaps, resolves redirects, validates allowed URLs, and finds PDF
    links.
  Wiring:
    Receives the configured target URL and allowed-host settings through
    Spring properties.
  Status:
    Fits the package. The target host is included in the configured host set;
    request overrides are restricted to configured hosts. Direct URL fallback
    respects robots disallow rules.


2. Target URL source of truth
-----------------------------

The default target is defined in one place:

  app.crawl.target-url=https://au-senior-citizen-savings-account.vercel.app/

There is no app.crawler.sitemap-url property and no /l URL mutation.

Manual flow:

  POST /api/crawl/run
      -> CrawlController resolves ?url=... or app.crawl.target-url
      -> validates X-Admin-Key and configured host
      -> CrawlJobManager.triggerAsyncRefresh(targetUrl)
      -> CrawlOrchestratorService.runCrawl(targetUrl)
      -> SitemapDiscoveryService.fetchRobotsInfo(targetUrl)
      -> SitemapDiscoveryService.discoverUrls(targetUrl, robotsInfo)
      -> ContentExtractorService.extract(...)
      -> KnowledgeBaseService.ingestText(...)

The authenticated admin endpoint follows the same target propagation:

  POST /api/admin/crawl/refresh?url=...
      -> AdminCrawlController
      -> CrawlJobManager
      -> CrawlOrchestratorService

Startup and scheduled runs use the same app.crawl.target-url value through
CrawlJobManager. Startup crawling is disabled by default.


3. Execution, robots, sitemap, and extraction flow
--------------------------------------------------

1. CrawlJobManager prevents a second crawl from starting while one is running.
2. CrawlOrchestratorService fetches robots.txt once for the target URL.
3. SitemapDiscoveryService uses sitemap entries from robots.txt when present.
4. If no sitemap entry is available, the target URL is attempted directly.
5. If sitemap parsing produces no usable candidates, the direct target URL is
   used as a fallback.
6. Direct fallback and discovered URLs are checked against scheme, configured
   hosts, excluded paths, and robots disallow paths.
7. Redirects are resolved with HEAD before extraction.
8. ContentExtractorService fetches HTML/PDF content with timeout, retry, and
   rate limiting.
9. PDF content is extracted in memory with PDFBox.
10. HTML removes navigation, headers, footers, scripts, forms, SVG, and other
    boilerplate before text normalization.
11. Title and final source URL are retained in ExtractedContent.
12. CrawlOrchestratorService hashes content, skips unchanged content, detects
    duplicate content, and calls KnowledgeBaseService.ingestText.
13. KnowledgeBaseService splits text and writes metadata-bearing chunks to the
    configured Pinecone VectorStore.
14. CrawlTrackingRepository records status, hashes, title, timestamps, chunk
    count, and errors in H2.


4. Issues fixed
---------------

Fixed incorrect removal behavior:
  URLs that were discovered but not processed because of max-pages-per-run are
  no longer marked REMOVED. Failed URLs are also not immediately converted to
  REMOVED.

Fixed robots bypass:
  Direct URL fallback now uses the actual robots disallow list instead of an
  empty list.

Fixed target-host PDF filtering:
  The configured target host is included in the allowed-host set, allowing PDF
  links on the target site to be discovered.

Fixed unauthenticated crawling:
  /api/crawl/run now requires X-Admin-Key and validates the URL host.

Fixed arbitrary host overrides:
  Request overrides are accepted only when their host is configured in
  app.crawler.allowed-hosts or matches the configured default target host.

Fixed duplicate robots requests:
  The orchestrator fetches robots information once and passes it into sitemap
  discovery.

Fixed HTML charset handling:
  ContentExtractorService reads the charset from Content-Type when present and
  falls back to UTF-8.

Fixed crawl success reporting:
  A run with failed URLs is no longer recorded as the last successful run.

Fixed inspection warnings:
  Admin controller methods now use ResponseEntity<?> instead of raw
  ResponseEntity.

Fixed configuration safety:
  OpenAI, Pinecone, and admin credentials are read from environment variables.
  Startup crawling is disabled by default.


5. Current configuration
------------------------

  app.crawl.target-url=https://au-senior-citizen-savings-account.vercel.app/
  app.crawler.allowed-hosts=www.au.bank.in,au.bank.in
  app.crawler.max-pages-per-run=10
  app.crawler.run-on-startup=false
  app.admin.api-key=${ADMIN_API_KEY}
  spring.ai.openai.api-key=${OPENAI_API_KEY}
  spring.ai.vectorstore.pinecone.api-key=${PINECONE_API_KEY}

For a different override host, add its hostname to app.crawler.allowed-hosts.

