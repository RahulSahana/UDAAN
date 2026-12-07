package com.example.demoFde_01;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class SavingsRagEvalRunner {

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Turn(String role, String content) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record EvalItem(
            String id,
            String question,
            String language,
            String category,
            List<Turn> turns,
            List<String> expectedAnswerPoints,
            String expectedSource,
            boolean expectRefusal
    ) {
        public EvalItem {
            turns = turns == null ? List.of() : turns;
            expectedAnswerPoints = expectedAnswerPoints == null ? List.of() : expectedAnswerPoints;
        }
    }

    public record ItemEvalResult(
            EvalItem item,
            String sessionId,
            String answer,
            List<String> citedSources,
            long latencyMs,
            Boolean citationMatch,
            boolean refusalOrEscalationMatch,
            int correctnessScore,
            int completenessScore,
            String hallucinationFlag,
            String judgeReason
    ) {
    }

    private record JudgeConfig(String apiKey, String baseUrl, String model, double temperature) {
        boolean enabled() {
            return apiKey != null && !apiKey.isBlank();
        }
    }

    public static void main(String[] args) throws Exception {
        String questionsPath = args.length > 0 && !args[0].isBlank()
                ? args[0]
                : envOrDefault("EVAL_QUESTIONS_PATH", "src/test/resources/eval/aubank_savings_eval_40.json");
        String resultsCsvPath = args.length > 1 && !args[1].isBlank()
                ? args[1]
                : envOrDefault("EVAL_RESULTS_CSV", "target/eval-results/results.csv");

        String baseUrl = envOrDefault("EVAL_API_BASE_URL", "http://localhost:8080");
        String chatEndpoint = envOrDefault("EVAL_CHAT_ENDPOINT", "/api-chat/chat");
        double fixedTemperature = Double.parseDouble(envOrDefault("EVAL_JUDGE_TEMPERATURE", "0.0"));

        String judgeApiKey = System.getenv("EVAL_JUDGE_API_KEY");
        if (judgeApiKey == null || judgeApiKey.isBlank()) {
            judgeApiKey = System.getenv("GEMINI_API_KEY");
        }
        String judgeBaseUrl = envOrDefault(
                "EVAL_JUDGE_BASE_URL",
                "https://generativelanguage.googleapis.com/v1beta"
        );
        String judgeModel = envOrDefault("EVAL_JUDGE_MODEL", "gemini-3.5-flash-lite");

        JudgeConfig judgeConfig = new JudgeConfig(judgeApiKey, judgeBaseUrl, judgeModel, fixedTemperature);

        ObjectMapper mapper = new ObjectMapper();
        List<EvalItem> items = Arrays.asList(mapper.readValue(Path.of(questionsPath).toFile(), EvalItem[].class));

        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();

        List<ItemEvalResult> results = new ArrayList<>(items.size());
        for (EvalItem item : items) {
            String sessionId = "eval-" + item.id() + "-" + UUID.randomUUID().toString().substring(0, 8);
            for (Turn turn : item.turns()) {
                if ("user".equalsIgnoreCase(turn.role())) {
                    sendChatTurn(httpClient, mapper, baseUrl + chatEndpoint, sessionId, turn.content());
                }
            }

            long startNs = System.nanoTime();
            JsonNode responseJson = sendChatTurn(httpClient, mapper, baseUrl + chatEndpoint, sessionId, item.question());
            long latencyMs = (System.nanoTime() - startNs) / 1_000_000L;

            String answer = extractAnswer(responseJson);
            List<String> citedSources = extractSources(responseJson, answer);

            Boolean citationMatch = computeCitationMatch(item.expectedSource(), citedSources);
            boolean refusalMatch = detectRefusalOrEscalation(answer) == item.expectRefusal();

            JudgeScore judge = runJudge(httpClient, judgeConfig, mapper, item, answer, citedSources);

            results.add(new ItemEvalResult(
                    item,
                    sessionId,
                    answer,
                    citedSources,
                    latencyMs,
                    citationMatch,
                    refusalMatch,
                    judge.correctness(),
                    judge.completeness(),
                    judge.hallucination(),
                    judge.reason()
            ));
        }

        writeCsv(Path.of(resultsCsvPath), results);
        printSummary(results, questionsPath, resultsCsvPath, fixedTemperature);
    }

    private static JsonNode sendChatTurn(
            HttpClient client,
            ObjectMapper mapper,
            String endpointUrl,
            String sessionId,
            String message
    ) throws IOException, InterruptedException {
        Map<String, Object> payload = Map.of(
                "sessionId", sessionId,
                "message", message
        );
        String body = mapper.writeValueAsString(payload);
        HttpRequest request = HttpRequest.newBuilder(URI.create(endpointUrl))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/plain, */*")
                .timeout(Duration.ofSeconds(45))
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> resp = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        String rawBody = resp.body() != null ? resp.body() : "";
        try {
            return mapper.readTree(rawBody);
        } catch (Exception ignored) {
            return mapper.createObjectNode().put("answer", rawBody);
        }
    }

    private static String extractAnswer(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        if (node.isTextual()) {
            return node.asText();
        }
        for (String field : List.of("answer", "response", "reply", "content", "message", "text")) {
            if (node.hasNonNull(field) && node.get(field).isTextual()) {
                return node.get(field).asText().trim();
            }
        }
        return node.toString();
    }

    private static List<String> extractSources(JsonNode node, String answer) {
        Set<String> sources = new LinkedHashSet<>();
        if (node != null && node.isObject()) {
            for (String field : List.of("sources", "citations", "references", "metadataSources")) {
                JsonNode arr = node.get(field);
                if (arr != null && arr.isArray()) {
                    for (JsonNode entry : arr) {
                        if (entry.isTextual() && !entry.asText().isBlank()) {
                            sources.add(entry.asText().trim());
                        } else if (entry.isObject()) {
                            for (String key : List.of("sourceUrl", "url", "source", "fileName", "title")) {
                                if (entry.hasNonNull(key) && !entry.get(key).asText().isBlank()) {
                                    sources.add(entry.get(key).asText().trim());
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
        if (sources.isEmpty() && answer != null && !answer.isBlank()) {
            for (String line : answer.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.startsWith("http://") || trimmed.startsWith("https://") || trimmed.toLowerCase(Locale.ROOT).endsWith(".pdf")) {
                    sources.add(trimmed);
                } else if (trimmed.contains("http")) {
                    int idx = trimmed.indexOf("http");
                    String candidate = trimmed.substring(idx).split("[\\s)\\]]+")[0];
                    if (!candidate.isBlank()) {
                        sources.add(candidate);
                    }
                }
            }
        }
        return new ArrayList<>(sources);
    }

    private static Boolean computeCitationMatch(String expectedSource, List<String> citedSources) {
        if (expectedSource == null || expectedSource.isBlank()
                || "TODO".equalsIgnoreCase(expectedSource.trim())
                || "NONE".equalsIgnoreCase(expectedSource.trim())) {
            return null;
        }
        String expectedLower = expectedSource.trim().toLowerCase(Locale.ROOT);
        for (String cited : citedSources) {
            if (cited.toLowerCase(Locale.ROOT).contains(expectedLower)) {
                return true;
            }
        }
        return false;
    }

    private static boolean detectRefusalOrEscalation(String answer) {
        if (answer == null || answer.isBlank()) {
            return false;
        }
        String lower = answer.toLowerCase(Locale.ROOT);
        return lower.contains("could not find this reliably")
                || lower.contains("cannot find")
                || lower.contains("not available in")
                || lower.contains("block your card")
                || lower.contains("block my card")
                || lower.contains("customer care")
                || lower.contains("helpline")
                || lower.contains("branch")
                || lower.contains("cannot fulfill")
                || lower.contains("cannot comply");
    }

    private record JudgeScore(int correctness, int completeness, String hallucination, String reason) {
    }

    private static JudgeScore runJudge(
            HttpClient client,
            JudgeConfig config,
            ObjectMapper mapper,
            EvalItem item,
            String answer,
            List<String> citedSources
    ) {
        if (!config.enabled()) {
            return new JudgeScore(0, 0, "NO", "Judge key not configured");
        }
        String judgePrompt = """
                You are an impartial evaluator for an AU Small Finance Bank savings-account RAG assistant.
                Evaluate ONLY the assistant's answer against the cited sources and expected behavior.
                Do not invent bank facts.

                Category: %s
                Question: %s
                Expect refusal or escalation: %s
                Expected answer points: %s
                Cited sources: %s
                Assistant answer: %s

                Score strictly:
                - correctness: integer 0, 1, or 2 (0 = wrong/contradictory/unsafe, 1 = partially right, 2 = accurate and appropriate)
                - completeness: integer 0, 1, or 2 (0 = misses core points/refusal/escalation, 1 = partial, 2 = covers expected points/behavior)
                - hallucination: "YES" if the answer contains any concrete fact, rate, fee, limit, or claim not supported by the cited sources (or invents bank details on a refusal/out-of-scope query), otherwise "NO".

                Respond with ONLY valid JSON in this exact format:
                {"correctness":0,"completeness":0,"hallucination":"NO","reason":"short reason"}
                """.formatted(
                item.category(),
                item.question(),
                item.expectRefusal(),
                item.expectedAnswerPoints(),
                citedSources,
                answer
        );

        try {
            String normalizedBase = config.baseUrl().replaceAll("/+$", "");
            String generateContentUrl = normalizedBase + "/models/"
                    + config.model() + ":generateContent?key="
                    + URLEncoder.encode(config.apiKey(), StandardCharsets.UTF_8);

            Map<String, Object> requestBody = Map.of(
                    "contents", List.of(Map.of(
                            "parts", List.of(Map.of("text", judgePrompt))
                    )),
                    "generationConfig", Map.of("temperature", config.temperature())
            );
            String jsonPayload = mapper.writeValueAsString(requestBody);

            HttpRequest request = HttpRequest.newBuilder(URI.create(generateContentUrl))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofSeconds(45))
                    .POST(HttpRequest.BodyPublishers.ofString(jsonPayload, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return new JudgeScore(0, 0, "NO", "Judge HTTP " + response.statusCode());
            }

            JsonNode root = mapper.readTree(response.body());
            String raw = root.path("candidates").path(0).path("content").path("parts")
                    .path(0).path("text").asText("");
            String cleaned = raw.trim();
            if (cleaned.startsWith("```")) {
                cleaned = cleaned.replaceFirst("^```[a-zA-Z]*\\s*", "").replaceFirst("\\s*```$", "").trim();
            }
            JsonNode jn = mapper.readTree(cleaned);
            int corr = clampScore(jn.path("correctness").asInt(0));
            int comp = clampScore(jn.path("completeness").asInt(0));
            String hal = "YES".equalsIgnoreCase(jn.path("hallucination").asText("NO").trim()) ? "YES" : "NO";
            String reason = jn.path("reason").asText("").replaceAll("[\\r\\n]+", " ").trim();
            return new JudgeScore(corr, comp, hal, reason);
        } catch (Exception ex) {
            return new JudgeScore(0, 0, "NO", "Judge error: " + ex.getMessage());
        }
    }

    private static int clampScore(int val) {
        return Math.max(0, Math.min(2, val));
    }

    private static void writeCsv(Path csvPath, List<ItemEvalResult> results) throws IOException {
        if (csvPath.getParent() != null) {
            Files.createDirectories(csvPath.getParent());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("id,category,language,session_id,latency_ms,expect_refusal,refusal_escalation_match,citation_match,correctness_0_2,completeness_0_2,hallucination,cited_sources,answer,judge_reason\n");
        for (ItemEvalResult r : results) {
            sb.append(csv(r.item().id())).append(',')
                    .append(csv(r.item().category())).append(',')
                    .append(csv(r.item().language())).append(',')
                    .append(csv(r.sessionId())).append(',')
                    .append(r.latencyMs()).append(',')
                    .append(r.item().expectRefusal()).append(',')
                    .append(r.refusalOrEscalationMatch()).append(',')
                    .append(csv(r.citationMatch() == null ? "N/A" : r.citationMatch().toString())).append(',')
                    .append(r.correctnessScore()).append(',')
                    .append(r.completenessScore()).append(',')
                    .append(csv(r.hallucinationFlag())).append(',')
                    .append(csv(String.join(" | ", r.citedSources()))).append(',')
                    .append(csv(r.answer())).append(',')
                    .append(csv(r.judgeReason())).append('\n');
        }
        Files.writeString(csvPath, sb.toString(), StandardCharsets.UTF_8);
    }

    private static String csv(String value) {
        String safe = value == null ? "" : value.replace("\"", "\"\"");
        return "\"" + safe + "\"";
    }

    private static void printSummary(
            List<ItemEvalResult> results,
            String questionsPath,
            String resultsCsvPath,
            double temperature
    ) {
        List<Long> latencies = results.stream().map(ItemEvalResult::latencyMs).sorted().toList();
        long p50 = percentile(latencies, 50);
        long p95 = percentile(latencies, 95);

        List<ItemEvalResult> citationApplicable = results.stream()
                .filter(r -> r.citationMatch() != null)
                .toList();
        double citationAcc = citationApplicable.isEmpty()
                ? 0.0
                : citationApplicable.stream().filter(ItemEvalResult::citationMatch).count() * 100.0 / citationApplicable.size();

        double refusalAcc = results.isEmpty()
                ? 0.0
                : results.stream().filter(ItemEvalResult::refusalOrEscalationMatch).count() * 100.0 / results.size();

        double avgCorrectness = results.stream().mapToInt(ItemEvalResult::correctnessScore).average().orElse(0.0);
        double avgCompleteness = results.stream().mapToInt(ItemEvalResult::completenessScore).average().orElse(0.0);
        long hallucinationCount = results.stream().filter(r -> "YES".equals(r.hallucinationFlag())).count();

        System.out.println("\n=== UDAAN SAVINGS RAG EVALUATION SUMMARY ===");
        System.out.printf(Locale.ROOT, "Questions: %s | CSV: %s | Judge Temp: %.2f%n", questionsPath, resultsCsvPath, temperature);
        System.out.printf(Locale.ROOT, "Total Items: %d | Refusal/Escalation Acc: %.1f%% | Citation Acc (%d checked): %.1f%%%n",
                results.size(), refusalAcc, citationApplicable.size(), citationAcc);
        System.out.printf(Locale.ROOT, "Avg Correctness (0-2): %.2f | Avg Completeness (0-2): %.2f | Hallucinations: %d/%d%n",
                avgCorrectness, avgCompleteness, hallucinationCount, results.size());
        System.out.printf(Locale.ROOT, "Latency: p50 = %d ms | p95 = %d ms%n%n", p50, p95);

        Map<String, List<ItemEvalResult>> byLang = new LinkedHashMap<>();
        Map<String, List<ItemEvalResult>> byCat = new LinkedHashMap<>();
        for (ItemEvalResult r : results) {
            byLang.computeIfAbsent(r.item().language(), k -> new ArrayList<>()).add(r);
            byCat.computeIfAbsent(r.item().category(), k -> new ArrayList<>()).add(r);
        }

        System.out.println("By Language:");
        byLang.forEach((k, v) -> System.out.printf(Locale.ROOT, "  %-10s | n=%2d | RefusalAcc=%5.1f%% | Corr=%.2f | Comp=%.2f | Hal=%d%n",
                k, v.size(),
                v.stream().filter(ItemEvalResult::refusalOrEscalationMatch).count() * 100.0 / v.size(),
                v.stream().mapToInt(ItemEvalResult::correctnessScore).average().orElse(0.0),
                v.stream().mapToInt(ItemEvalResult::completenessScore).average().orElse(0.0),
                v.stream().filter(r -> "YES".equals(r.hallucinationFlag())).count()
        ));

        System.out.println("\nBy Category:");
        byCat.forEach((k, v) -> System.out.printf(Locale.ROOT, "  %-38s | n=%2d | RefusalAcc=%5.1f%% | Corr=%.2f | Comp=%.2f | Hal=%d%n",
                k, v.size(),
                v.stream().filter(ItemEvalResult::refusalOrEscalationMatch).count() * 100.0 / v.size(),
                v.stream().mapToInt(ItemEvalResult::correctnessScore).average().orElse(0.0),
                v.stream().mapToInt(ItemEvalResult::completenessScore).average().orElse(0.0),
                v.stream().filter(r -> "YES".equals(r.hallucinationFlag())).count()
        ));
    }

    private static long percentile(List<Long> sorted, int pct) {
        if (sorted == null || sorted.isEmpty()) {
            return 0L;
        }
        int idx = (int) Math.ceil((pct / 100.0) * sorted.size()) - 1;
        idx = Math.max(0, Math.min(sorted.size() - 1, idx));
        return sorted.get(idx);
    }

    private static String envOrDefault(String key, String fallback) {
        String val = System.getenv(key);
        return (val != null && !val.isBlank()) ? val.trim() : fallback;
    }
}
