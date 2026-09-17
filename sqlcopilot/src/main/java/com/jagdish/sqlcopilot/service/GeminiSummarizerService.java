package com.jagdish.sqlcopilot.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

@Service
public class GeminiSummarizerService {

    @Value("${gemini.api.key}")
    private String apiKey;

    private final RestClient restClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public GeminiSummarizerService() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(30000);
        // Was 30000. Bumped since the confirmed failure mode is a genuine
        // "Read timed out" -- the connection succeeds, Gemini just takes
        // longer than 30s to respond sometimes (likely free-tier queuing
        // priority, not anything wrong with the request itself). This alone
        // won't guarantee success, just gives a borderline-slow response
        // more room before giving up.
        factory.setReadTimeout(40000);

        this.restClient = RestClient.builder()
                .requestFactory(factory)
                .build();
    }

    public Map<String, String> summarizeAndRecommendChart(String userQuestion, String dbJsonResult) {
        if (dbJsonResult == null || dbJsonResult.isBlank() || "[]".equals(dbJsonResult.trim())) {
            return Map.of("summary", "No data was found for this query.", "chartType", "NONE");
        }

        String url = "https://generativelanguage.googleapis.com/v1beta/models/gemini-3.6-flash:generateContent?key=" + apiKey;

        String prompt = """
            You are an expert business supply chain assistant.
            A user asked a database question, and the database returned the following JSON result.
            
            User Question: "%s"
            Database Result: %s
            
            Task:
            1. Summarize the answer clearly and concisely in natural language without inventing data.
            2. Decide which Recharts graph format is best suited to display this data:
               - "BAR": for categorical rankings, entity comparisons, or aging buckets.
               - "LINE": for time-series / monthly trends over multiple dates.
               - "PIE": for part-to-whole distributions (5 or fewer categories).
               - "NONE": for single scalar values, pure text answers, or if data is empty.
            
            Return ONLY a raw JSON object with this exact structure (no markdown, no backticks):
            {"summary": "your text summary here", "chartType": "BAR" | "LINE" | "PIE" | "NONE"}
            """.formatted(userQuestion, dbJsonResult);

        Map<String, Object> requestBody = Map.of(
                "contents", List.of(
                        Map.of("parts", List.of(Map.of("text", prompt)))
                )
        );

        // Retries ONLY on a network/timeout exception (the confirmed failure
        // mode -- "Read timed out"), up to 2 attempts total with a short
        // pause between. Deliberately does NOT retry a non-2xx status or a
        // 2xx-with-no-candidates response -- those are rate-limit/quota/
        // safety-block cases that an instant identical retry is very
        // unlikely to fix, so retrying them would just spend another
        // request for no real benefit. This targets the specific problem
        // that's actually been observed, not every possible failure mode.
        int maxAttempts = 2;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                // The ultimate bypass: .exchange() ignores all Spring Boot content-type checks
                // and forcefully reads the raw data stream directly from the connection.
                org.springframework.http.HttpStatusCode[] statusHolder = new org.springframework.http.HttpStatusCode[1];
                String rawJsonResponse = restClient.post()
                        .uri(url)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .body(requestBody)
                        .exchange((request, response) -> {
                            statusHolder[0] = response.getStatusCode();
                            return new String(response.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                        });

                // Was previously unchecked -- rate-limit/quota/safety-block responses come
                // back with a different JSON shape than success (no "candidates" key at
                // all), so the old code silently fell through to the generic fallback with
                // NOTHING printed anywhere. This is exactly what happened on a real run:
                // fast response, no timeout, no error line -- because there was nothing to
                // catch, just a shape mismatch nobody was checking for. Logging the raw
                // body on any non-2xx status (or a missing candidates list) means the next
                // silent failure actually shows the real reason (quota exceeded, blocked
                // content, invalid key, etc.) instead of vanishing without a trace.
                if (!statusHolder[0].is2xxSuccessful()) {
                    System.err.println("Gemini API returned HTTP " + statusHolder[0] + ": " + rawJsonResponse);
                    return Map.of("summary", "Query executed successfully.", "chartType", "NONE");
                }

                Map<?, ?> response = objectMapper.readValue(rawJsonResponse, Map.class);

                List<?> candidates = (List<?>) response.get("candidates");
                if (candidates != null && !candidates.isEmpty()) {
                    Map<?, ?> firstCandidate = (Map<?, ?>) candidates.get(0);
                    Map<?, ?> content = (Map<?, ?>) firstCandidate.get("content");
                    List<?> parts = (List<?>) content.get("parts");
                    Map<?, ?> firstPart = (Map<?, ?>) parts.get(0);
                    String rawText = ((String) firstPart.get("text")).trim();

                    // Clean potential markdown wrap
                    rawText = rawText.replaceAll("```json", "").replaceAll("```", "").trim();

                    JsonNode rootNode = objectMapper.readTree(rawText);
                    String summary = rootNode.path("summary").asText("Data processed successfully.");
                    String chartType = rootNode.path("chartType").asText("NONE").toUpperCase();

                    return Map.of("summary", summary, "chartType", chartType);
                } else {
                    // 2xx status but no candidates -- typically a safety block
                    // (promptFeedback.blockReason) rather than a hard error. Log the raw
                    // body so this is diagnosable instead of silent too.
                    System.err.println("Gemini returned no candidates (200 OK): " + rawJsonResponse);
                    return Map.of("summary", "Query executed successfully.", "chartType", "NONE");
                }
            } catch (Exception e) {
                System.err.println("Gemini Parsing Error (attempt " + attempt + "/" + maxAttempts + "): " + e.getMessage());
                if (attempt < maxAttempts) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                    // loop again for the retry
                }
            }
        }

        return Map.of("summary", "Query executed successfully.", "chartType", "NONE");
    }
}