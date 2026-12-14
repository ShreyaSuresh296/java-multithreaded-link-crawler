import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SmartLinkCrawler {

    // 1. THE SHARED WHITEBOARD (Thread-Safe Set to prevent duplicate checks)
    private static final Set<String> visitedUrls = ConcurrentHashMap.newKeySet();

    // 2. THREAD-SAFE REPORT LIST (Collects results safely from all 8 threads)
    private static final List<AuditResult> auditResults = new CopyOnWriteArrayList<>();

    // 3. HTTP CLIENT
    private static final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    // 4. REGEX PATTERN TO EXTRACT HTML LINKS
    private static final Pattern LINK_PATTERN = Pattern.compile(
            "<a\\s+[^>]*href=[\"']([^\"'#]+)[\"']",
            Pattern.CASE_INSENSITIVE);

    // Helper class (OOP) to represent one row in our final CSV report
    static class AuditResult {
        String url;
        int statusCode;
        long responseTimeMs;
        String healthStatus;

        AuditResult(String url, int statusCode, long responseTimeMs, String healthStatus) {
            this.url = url;
            this.statusCode = statusCode;
            this.responseTimeMs = responseTimeMs;
            this.healthStatus = healthStatus;
        }
    }

    public static void main(String[] args) throws Exception {
        String targetWebsite = "https://books.toscrape.com/";

        System.out.println("Step 1: Fetching homepage HTML from: " + targetWebsite);
        String htmlContent = fetchHtml(targetWebsite);

        if (htmlContent == null) {
            System.out.println("Failed to load starting webpage. Check your internet connection.");
            return;
        }

        // Extract all links automatically
        Set<String> extractedLinks = extractLinksFromHtml(targetWebsite, htmlContent);
        System.out.println("Step 2: Found " + extractedLinks.size() + " unique links. Starting audit...\n");

        // Run audit across 8 concurrent worker threads
        int numberOfThreads = 8;
        ExecutorService executor = Executors.newFixedThreadPool(numberOfThreads);
        long startTime = System.currentTimeMillis();

        for (String link : extractedLinks) {
            executor.submit(() -> checkSingleUrl(link));
        }

        executor.shutdown();
        executor.awaitTermination(2, TimeUnit.MINUTES);

        long totalTime = System.currentTimeMillis() - startTime;
        System.out.println("\nAudit Complete! Checked " + visitedUrls.size() + " links in " + totalTime + " ms.");

        // Step 3: Export all collected results to a CSV file
        exportToCsv("audit_report.csv");
    }

    private static String fetchHtml(String url) {
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .GET()
                    .timeout(Duration.ofSeconds(10))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            return response.body();
        } catch (Exception e) {
            System.out.println("Error downloading HTML: " + e.getMessage());
            return null;
        }
    }

    private static Set<String> extractLinksFromHtml(String baseUrl, String html) {
        Set<String> links = new HashSet<>();
        Matcher matcher = LINK_PATTERN.matcher(html);
        URI baseUri = URI.create(baseUrl);

        while (matcher.find()) {
            String rawLink = matcher.group(1).trim();
            if (rawLink.startsWith("mailto:") || rawLink.startsWith("javascript:") || rawLink.isEmpty()) {
                continue;
            }
            try {
                String cleanUrl = baseUri.resolve(rawLink).toString();
                if (cleanUrl.startsWith("http://") || cleanUrl.startsWith("https://")) {
                    links.add(cleanUrl);
                }
            } catch (IllegalArgumentException ignored) {
            }
        }
        return links;
    }

    private static void checkSingleUrl(String url) {
        if (!visitedUrls.add(url)) {
            return;
        }

        String threadName = Thread.currentThread().getName();
        long start = System.currentTimeMillis();

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .method("HEAD", HttpRequest.BodyPublishers.noBody())
                    .timeout(Duration.ofSeconds(5))
                    .build();

            HttpResponse<Void> response = httpClient.send(request, HttpResponse.BodyHandlers.discarding());
            long elapsed = System.currentTimeMillis() - start;
            int status = response.statusCode();

            String health;
            if (status >= 400) {
                health = "BROKEN";
                System.out.printf("[%s] ❌ BROKEN (%d) -> %s (%d ms)%n", threadName, status, url, elapsed);
            } else if (elapsed > 1500) {
                health = "SLOW";
                System.out.printf("[%s] ⚠️ SLOW   (%d) -> %s (%d ms)%n", threadName, status, url, elapsed);
            } else {
                health = "OK";
                System.out.printf("[%s] ✅ OK     (%d) -> %s (%d ms)%n", threadName, status, url, elapsed);
            }

            // Save result safely into our shared thread-safe list
            auditResults.add(new AuditResult(url, status, elapsed, health));

        } catch (Exception e) {
            long elapsed = System.currentTimeMillis() - start;
            System.out.printf("[%s] 💀 DEAD   (Error) -> %s (%d ms)%n", threadName, url, elapsed);
            auditResults.add(new AuditResult(url, 0, elapsed, "DEAD_DOMAIN"));
        }
    }

    // 5. FILE I/O: Writes all audit results into a clean CSV spreadsheet
    private static void exportToCsv(String fileName) {
        // try-with-resources automatically closes the file safely after writing
        try (BufferedWriter writer = new BufferedWriter(new FileWriter(fileName))) {
            // Write CSV Column Headers
            writer.write("URL,Status Code,Response Time (ms),Health Status");
            writer.newLine();

            // Write each checked link as a new row
            for (AuditResult result : auditResults) {
                // Wrap URL in quotes in case the URL contains a comma
                writer.write(String.format("\"%s\",%d,%d,%s",
                        result.url,
                        result.statusCode,
                        result.responseTimeMs,
                        result.healthStatus));
                writer.newLine();
            }

            System.out.println("Report successfully saved to: " + fileName);
        } catch (IOException e) {
            System.out.println("Failed to write CSV report: " + e.getMessage());
        }
    }
}