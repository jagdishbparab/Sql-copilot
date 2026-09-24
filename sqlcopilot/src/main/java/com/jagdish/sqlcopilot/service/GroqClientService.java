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
            10. If a filter value looks like an ID code (short alphanumeric, e.g. PL01, PD01, CUS0328), filter on the corresponding _id column. Only filter on a _name column when the value is a full descriptive name (e.g. "Goa Facility").
            11. inventory is a snapshot log: a single (plant_id, material_id) pair can have many rows across time, one per last_updated. It is NEVER correct to SUM(total_amount_usd) or SUM(quantity) directly across raw inventory rows for a valuation or stock question — this double-counts every snapshot in the date range. ALWAYS first reduce to one row per (plant_id, material_id) — the latest last_updated on or before the target date — using a CTE with ROW_NUMBER() OVER (PARTITION BY plant_id, material_id ORDER BY last_updated DESC), filter to rn = 1 INSIDE that CTE (or immediately after), and only THEN join to material/plant/country and aggregate. See the corrected inventory examples below for the exact pattern to follow — do not fall back to a plain SUM(...) ... GROUP BY over raw inventory rows even if it looks structurally similar to a backlog example.
            12. backlog has one row per order (no dedup needed, unlike inventory). "Past Due" / "Future Due" have two distinct meanings — choose correctly: (a) if the question does NOT name a specific period (year/quarter/month), use the all-time/unbounded condition alone (shipping_date < CURRENT_DATE for past due, shipping_date >= CURRENT_DATE for future due) — do not add any other date bound; (b) if the question DOES name a specific period, add that period's start/end bound on top of the past/future condition. shipping_date IS NULL (Pending Due) is never period-bound either way — always include it in a Pending Due total regardless of any period named. See the backlog date examples below for the exact pattern to follow.
            13. For ANY backlog question naming a year/quarter/month (not just Past/Future Due), filter shipping_date with a plain range (>= start AND < end) — never JOIN date_record to filter by period — and always OR in "shipping_date IS NULL" so Pending Due orders are never dropped by a period filter.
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
                   -- backlog is NOT a snapshot log like inventory -- one row per order, so no dedup is needed here.
                
                Q: "Current raw material stock by plant, as of today"
                    A: WITH latest AS (
                         SELECT i.*, ROW_NUMBER() OVER (PARTITION BY i.plant_id, i.material_id ORDER BY i.last_updated DESC) AS rn
                         FROM inventory i
                         JOIN date_record d ON i.last_updated = d.date_value
                         WHERE d.date_value <= CURRENT_DATE
                       )
                       SELECT p.plant_name, SUM(l.quantity) AS total_qty
                       FROM latest l
                       JOIN material m ON l.material_id = m.material_id
                       JOIN plant p ON l.plant_id = p.plant_id
                       WHERE l.rn = 1 AND m.material_type = 'RM'
                       GROUP BY p.plant_name;
                       -- Note: inventory is a snapshot log (many rows per plant_id+material_id over time).
                       -- The ROW_NUMBER/rn=1 step picks only the latest snapshot on or before the target date
                       -- BEFORE joining to material/plant and aggregating -- summing raw inventory rows directly
                       -- would double-count every historical snapshot in range. Always dedup first, then join/filter/aggregate.
                
                Q: "Show backlog orders shipping to Japan with product name and plant name"
                    A: SELECT b.customer_id, p.product_name, pl.plant_name, c.country_name
                       FROM backlog b
                       JOIN product p ON b.product_id = p.product_id
                       JOIN plant pl ON b.plant_id = pl.plant_id
                       JOIN country c ON b.country_code = c.country_code
                       WHERE c.country_name ILIKE '%%Japan%%';
                       -- Note: three separate joins off the central backlog table (product, plant, country) —\s
                       -- each is a direct one-hop FK join, not chained through each other.
                Q: "Show total backlog amount for customers based in Germany"
                    A: SELECT SUM(b.total_amount_usd) AS total
                       FROM backlog b
                       JOIN customer cu ON b.customer_id = cu.customer_id
                       JOIN country c ON cu.country_code = c.country_code
                       WHERE c.country_name ILIKE '%%Germany%%';
                       -- Note: "customers based in" means the CUSTOMER's country, so join via customer, not backlog.country_code directly.
                
                Q: "Show total finished goods inventory value by country as of today"
                    A: WITH latest AS (
                         SELECT i.*, ROW_NUMBER() OVER (PARTITION BY i.plant_id, i.material_id ORDER BY i.last_updated DESC) AS rn
                         FROM inventory i
                         JOIN date_record d ON i.last_updated = d.date_value
                         WHERE d.date_value <= CURRENT_DATE
                       )
                       SELECT c.country_name, SUM(l.total_amount_usd) AS total_value
                       FROM latest l
                       JOIN material m ON l.material_id = m.material_id
                       JOIN plant p ON l.plant_id = p.plant_id
                       JOIN country c ON p.country_code = c.country_code
                       WHERE l.rn = 1 AND m.material_type = 'FG'
                       GROUP BY c.country_name;
                       -- Note: same dedup-before-join-and-aggregate pattern as above -- this applies to EVERY
                       -- inventory valuation/quantity question, not just this one. "Finished goods" filters
                       -- material.material_type, never product. Country comes via plant, never inventory directly.
                       -- total_amount_usd is already precomputed per row -- no manual price * quantity math needed.
                
                Q: "When did each raw material enter the warehouse for plant PL01"
                    A: SELECT m.material_name, i.stock_origin_date
                       FROM inventory i
                       JOIN material m ON i.material_id = m.material_id
                       JOIN plant p ON i.plant_id = p.plant_id
                       WHERE p.plant_id = 'PL01' AND m.material_type = 'RM';
                       -- Note: PL01 is an ID code, so filter on p.plant_id, not p.plant_name.
                       -- material_type lives on material, not inventory, so material must be joined to filter on it.
                       -- No dedup needed here -- this asks for a per-row fact (origin date), not an aggregated valuation/stock total.
                Q: "What is total backlog quantity for customer CUS0328"
                    A: SELECT SUM(quantity) AS total_quantity
                       FROM backlog
                       WHERE customer_id = 'CUS0328';
                       -- Note: CUS0328 is an ID code, so filter on customer_id, not customer_name.

                Q: "Total past due backlog amount in Q2 2026"
                    A: SELECT SUM(total_amount_usd) AS total
                       FROM backlog
                       WHERE shipping_date < CURRENT_DATE
                         AND shipping_date >= '2026-04-01' AND shipping_date < '2026-07-01';
                       -- Note: period named (Q2 2026), so bounded by that period's start/end IN ADDITION to the past-due condition.
                       -- If no period were named, use just "WHERE shipping_date < CURRENT_DATE" with no extra date bound.
                       -- Pending Due (shipping_date IS NULL) is NEVER period-bound either way, even if a period is named.
                       Q: "Top customer by backlog value in 2026"
                           A: SELECT c.customer_name, SUM(b.total_amount_usd) AS total
                              FROM backlog b
                              JOIN customer c ON b.customer_id = c.customer_id
                              WHERE b.shipping_date IS NULL
                                 OR (b.shipping_date >= '2026-01-01' AND b.shipping_date < '2027-01-01')
                              GROUP BY c.customer_name ORDER BY total DESC LIMIT 1;
                              -- Note: period filters use a plain range, never a date_record JOIN. The
                              -- date_record JOIN pattern above is ONLY for comparing two date columns
                              -- against each other (e.g. shipping vs requested) -- never for filtering
                              -- a single date column against a year/quarter/month range.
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