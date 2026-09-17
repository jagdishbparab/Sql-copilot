package com.jagdish.sqlcopilot.service;

import com.jagdish.sqlcopilot.dto.ChatResponse;
import org.springframework.stereotype.Service;

import java.util.Map;

@Service
public class OrchestratorService {

    private final RagEngineService ragEngineService;
    private final LlmClientService llmClientService;
    private final GroqClientService groqClientService;
    private final SqlExecutorService sqlExecutorService;
    private final GeminiSummarizerService geminiSummarizerService;

    public OrchestratorService(RagEngineService ragEngineService,
                               LlmClientService llmClientService,
                               GroqClientService groqClientService,
                               SqlExecutorService sqlExecutorService,
                               GeminiSummarizerService geminiSummarizerService) {
        this.ragEngineService = ragEngineService;
        this.llmClientService = llmClientService;
        this.groqClientService = groqClientService;
        this.sqlExecutorService = sqlExecutorService;
        this.geminiSummarizerService = geminiSummarizerService;
    }

    public ChatResponse processUserQuery(String userQuestion, String modelPreference) {
        System.out.println("==================================================");
        System.out.println("1. USER QUESTION: " + userQuestion);

        // 1. Fetch table rules from vector store
        String skillRules = ragEngineService.findRelevantSkills(userQuestion);
        String rawSql = "";

        // 2. Generate SQL using requested model with Fail-Safe Fallback
        if ("groq".equalsIgnoreCase(modelPreference)) {
            try {
                System.out.println("2. Attempting SQL generation with Cloud GROQ API...");
                rawSql = groqClientService.generateSql(userQuestion, skillRules);
            } catch (Exception e) {
                System.err.println("Groq API failed. Silently falling back to local Qwen model.");
                rawSql = llmClientService.generateSql(userQuestion, skillRules);
            }
        } else {
            System.out.println("2. Executing SQL generation with Local QWEN model...");
            rawSql = llmClientService.generateSql(userQuestion, skillRules);
        }

        // 3. Clean SQL tags
        String cleanSql = cleanQuery(rawSql);
        System.out.println("EXECUTING SQL:\n" + cleanSql);

        // 4. Execute SQL against database
        String rawDbResult = sqlExecutorService.executeDatabaseQuery(cleanSql);

        // 5. Summarize using Gemini & Get Chart Recommendation
        Map<String, String> aiInsight = geminiSummarizerService.summarizeAndRecommendChart(userQuestion, rawDbResult);
        String summary = aiInsight.get("summary");
        String chartType = aiInsight.get("chartType");

        System.out.println("GEMINI SUMMARY:\n" + summary);
        System.out.println("CHART RECOMMENDATION: " + chartType);
        System.out.println("==================================================");

        // Return all fields for the frontend, including new chartType
        return new ChatResponse(summary, rawDbResult, cleanSql, chartType);
    }

    public void saveNewSkill(String name, String rules) {
        ragEngineService.saveSkill(name, rules);
    }

    private String cleanQuery(String rawAiResponse) {
        if (rawAiResponse == null) return "";

        String sql = rawAiResponse;

        int startIndex = sql.indexOf("```sql");
        if (startIndex != -1) {
            int endIndex = sql.indexOf("```", startIndex + 6);
            if (endIndex != -1) {
                sql = sql.substring(startIndex + 6, endIndex);
            }
        }

        sql = sql.replaceAll("```sql", "")
                .replaceAll("```", "")
                .trim();

        int semicolonIndex = sql.indexOf(';');
        if (semicolonIndex != -1) {
            sql = sql.substring(0, semicolonIndex + 1);
        }

        return sql.trim();
    }
}