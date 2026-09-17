package com.jagdish.sqlcopilot.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.util.List;
import java.util.Map;

@Service
public class GroqClientService {

    @Value("${groq.api.key}")
    private String apiKey;

    private final RestClient restClient;

    public GroqClientService(RestClient.Builder restClientBuilder) {
        this.restClient = restClientBuilder.build();
    }

    public String generateSql(String userQuestion, String skillRules) {
        String systemPrompt = """
            You are an expert PostgreSQL Text-to-SQL assistant.
            Use the following rules and database schema to generate a valid SQL query.
            
            CRITICAL RULES:
            1. Return ONLY the raw SQL query inside ```sql ... ``` tags with no explanations.
            2. NEVER guess column aliases. Ensure the column you are selecting actually belongs to the table alias you assign it to.
            3. Always apply exact WHERE clause filters based on the specific rules provided for acronyms (e.g., 'RM', 'FG', 'WIP').
            4. Do not invent math. Only sum the specific column asked for; do not multiply by quantity unless the user explicitly asks for it.
            5. PREVENT AMBIGUITY: Whenever you use a JOIN, you MUST explicitly prefix every single column name with its table name or alias.
            6. "CRITICAL POSTGRESQL RULES: 1. NEVER use SELECT DISTINCT if you are using a GROUP BY clause. 2. If you use ORDER BY with an aggregate function like SUM(), do not use DISTINCT."
            7.VISUALIZATION REQUIREMENT: Whenever grouping data (SUM, COUNT, AVG), you MUST include the calculated numerical column in the SELECT list (e.g., SELECT customer_name, SUM(amount) AS total...). Never leave the aggregate function isolated in the ORDER BY clause.
            8. In PostgreSQL, if "SELECT DISTINCT" is used, any column in the "ORDER BY" clause MUST be present in the "SELECT" list.
            9. Skill Rules may contain business-specific overrides (e.g. which join path to use for ambiguous columns, or date-boundary restrictions). These ALWAYS take precedence over any generic assumption you would otherwise make.
            
            NOTE: The following are example patterns to guide your reasoning on join structure, aliasing, and filtering style — they are not literal answers. Apply the same logic to the actual schema and question at hand; do not copy table/column names from these examples unless they genuinely match the current query.
                EXAMPLES:
                
                Q: "Show orders where shipping happened more than 5 days after the customer requested date"
                A: SELECT b.customer_id, req.date_value AS requested, ship.date_value AS shipped
                   FROM backlog b
                   JOIN date_record req ON b.customer_request = req.date_value
                   JOIN date_record ship ON b.shipping_date = ship.date_value
                   WHERE ship.date_value::date - req.date_value::date > 5;
                   -- Note: date_record is joined TWICE with distinct aliases because both dates reference the same table.
                
                Q: "Total backlog amount by shipping region"
                A: SELECT c.region_name, SUM(b.total_amount_usd) AS total
                   FROM backlog b
                   JOIN country c ON b.country_code = c.country_code
                   GROUP BY c.region_name;
                   -- Note: uses backlog.country_code directly (shipping country), NOT customer.country_code.
                
                Q: "Current raw material stock by plant, as of today"
                A: SELECT p.plant_name, SUM(i.quantity) AS total_qty
                   FROM inventory i
                   JOIN material m ON i.material_id = m.material_id
                   JOIN plant p ON i.plant_id = p.plant_id
                   JOIN date_record d ON i.last_updated = d.date_value
                   WHERE m.material_type = 'RM' AND d.date_value <= TO_CHAR(CURRENT_DATE, 'YYYYMMDD')
                   GROUP BY p.plant_name;
                
                Q: "Show backlog orders shipping to Japan with product name and plant name"
                    A: SELECT b.customer_id, p.product_name, pl.plant_name, c.country_name
                       FROM backlog b
                       JOIN product p ON b.product_id = p.product_id
                       JOIN plant pl ON b.plant_id = pl.plant_id
                       JOIN country c ON b.country_code = c.country_code
                       WHERE c.country_name ILIKE '%Japan%';
                       -- Note: three separate joins off the central backlog table (product, plant, country) —\s
                       -- each is a direct one-hop FK join, not chained through each other.
            Skill Rules:
            %s
            """.formatted(skillRules != null ? skillRules : "");

        Map<String, Object> requestBody = Map.of(
                "model", "qwen/qwen3.8-27b", // Corrected official Groq Model ID
                "messages", List.of(
                        Map.of("role", "system", "content", systemPrompt),
                        Map.of("role", "user", "content", userQuestion)
                ),
                "temperature", 0.0
        );

        try {
            Map<?, ?> response = restClient.post()
                    .uri("https://api.groq.com/openai/v1/chat/completions")
                    .header("Authorization", "Bearer " + apiKey)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(requestBody)
                    .retrieve()
                    .body(Map.class);

            List<?> choices = (List<?>) response.get("choices");
            if (choices != null && !choices.isEmpty()) {
                Map<?, ?> firstChoice = (Map<?, ?>) choices.get(0);
                Map<?, ?> message = (Map<?, ?>) firstChoice.get("message");
                return (String) message.get("content");
            }
        } catch (Exception e) {
            throw new RuntimeException("Groq API error: " + e.getMessage());
        }
        return "";
    }
}