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

    // Reusing the SAME Groq account key already used for the Qwen query-gen
    // model -- a Groq API key is account-level, not model-specific, so one
    // key can call any model on their platform (Qwen, Llama, etc.). This is
    // the same property name your Qwen service already reads -- confirm the
    // exact property key matches what's in application.properties.
    @Value("${groq.api.key}")
    private String apiKey;

    private static final String GROQ_MODEL = "openai/gpt-oss-120b";
    // ^ Verify this exact model string against Groq's current model list
    // (console.groq.com/docs/models) before deploying -- Groq periodically
    // renames/deprecates model identifiers (e.g. older 3.1-70b names were
    // retired), and an outdated string here fails at request time, not
    // compile time.

    private final RestClient restClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    public GeminiSummarizerService() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(30000);
        // Kept the same 40s read timeout reasoning as before -- Groq is
        // generally much faster than Gemini's free tier, but keeping this
        // generous is harmless and avoids reintroducing the exact "Read
        // timed out" failure mode this was originally bumped to fix.
        factory.setReadTimeout(40000);

        this.restClient = RestClient.builder()
                .requestFactory(factory)
                .build();
    }

    public Map<String, String> summarizeAndRecommendChart(String userQuestion, String dbJsonResult) {
        if (dbJsonResult == null || dbJsonResult.isBlank() || "[]".equals(dbJsonResult.trim())) {
            return Map.of("summary", "No data was found for this query.", "chartType", "NONE");
        }

        // Groq's OpenAI-compatible endpoint -- auth is a Bearer header, NOT
        // a ?key= query param like Gemini used.
        String url = "https://api.groq.com/openai/v1/chat/completions";

        String prompt = """
                You are an expert business supply chain assistant.
                A user asked a database question, and the database returned the following JSON result.
                
                User Question: "%s"
                Database Result: %s
                
                                Task:
                                1. Summarize the answer clearly and concisely in natural language without inventing data.
                                   FORMAT RULE: if the Database Result contains MULTIPLE ranked or listed items (e.g. a
                                   "top N" / "highest" / "lowest" question, or any result with several rows each having
                                    a name and a value), format the summary as a NUMBERED LIST -- one item per line, in
                                    the form "1. <name>: <value>", separated by real newline characters (\\\\n) inside the
                                    JSON string. Do NOT merge them into one run-on sentence.
                                    If the Database Result is a SINGLE scalar value (one total, one count, one answer),
                                    keep it as ONE concise sentence -- do not force a list for a single value.
                                2. Decide which Recharts graph format is best suited to display this data:
                   - "BAR": for categorical rankings, entity comparisons, or aging buckets.
                   - "LINE": for time-series / monthly trends over multiple dates.
                   - "PIE": for part-to-whole distributions (5 or fewer categories).
                   - "NONE": for single scalar values, pure text answers, or if data is empty.
                
                Return ONLY a raw JSON object with this exact structure (no markdown, no backticks):
                {"summary": "your text summary here", "chartType": "BAR" | "LINE" | "PIE" | "NONE"}
                """.formatted(userQuestion, dbJsonResult);

        Map<String, Object> requestBody = Map.of(
                "model", GROQ_MODEL,
                "messages", List.of(
                        Map.of("role", "user", "content", prompt)
                ),
                // Groq supports forcing valid JSON output on compatible models --
                // reduces (but per the markdown-stripping kept below, doesn't
                // 100% eliminate) the chance of a stray ```json wrapper.
                "response_format", Map.of("type", "json_object")
        );

        // Same retry discipline as before: ONLY retry on a network/timeout
        // exception, never on a non-2xx status or an empty response -- those
        // are rate-limit/quota/content-filter cases an instant retry won't fix.
        int maxAttempts = 2;
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                org.springframework.http.HttpStatusCode[] statusHolder = new org.springframework.http.HttpStatusCode[1];
                String rawJsonResponse = restClient.post()
                        .uri(url)
                        .header("Authorization", "Bearer " + apiKey)
                        .contentType(MediaType.APPLICATION_JSON)
                        .accept(MediaType.APPLICATION_JSON)
                        .body(requestBody)
                        .exchange((request, response) -> {
                            statusHolder[0] = response.getStatusCode();
                            return new String(response.getBody().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                        });

                // Same reasoning as before: log the raw body on any non-2xx
                // status instead of silently falling through, so a real
                // failure (bad key, rate limit, invalid model name) is
                // actually visible in the logs.
                if (!statusHolder[0].is2xxSuccessful()) {
                    System.err.println("Groq API returned HTTP " + statusHolder[0] + ": " + rawJsonResponse);
                    return Map.of("summary", "Query executed successfully.", "chartType", "NONE");
                }

                Map<?, ?> response = objectMapper.readValue(rawJsonResponse, Map.class);

                // Groq/OpenAI shape: response.choices[0].message.content
                // (different from Gemini's candidates[0].content.parts[0].text)
                List<?> choices = (List<?>) response.get("choices");
                if (choices != null && !choices.isEmpty()) {
                    Map<?, ?> firstChoice = (Map<?, ?>) choices.get(0);
                    Map<?, ?> message = (Map<?, ?>) firstChoice.get("message");
                    String rawText = ((String) message.get("content")).trim();

                    // Kept as a safety net even with response_format set --
                    // cheap insurance against an occasional markdown-wrapped
                    // reply slipping through.
                    rawText = rawText.replaceAll("```json", "").replaceAll("```", "").trim();

                    JsonNode rootNode = objectMapper.readTree(rawText);
                    String summary = rootNode.path("summary").asText("Data processed successfully.");
                    String chartType = rootNode.path("chartType").asText("NONE").toUpperCase();

                    return Map.of("summary", summary, "chartType", chartType);
                } else {
                    // 2xx but no choices -- typically a content filter or
                    // malformed request rather than a hard error.
                    System.err.println("Groq returned no choices (200 OK): " + rawJsonResponse);
                    return Map.of("summary", "Query executed successfully.", "chartType", "NONE");
                }
            } catch (Exception e) {
                System.err.println("Groq Parsing Error (attempt " + attempt + "/" + maxAttempts + "): " + e.getMessage());
                if (attempt < maxAttempts) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }

        return Map.of("summary", "Query executed successfully.", "chartType", "NONE");
    }
}