package com.jagdish.sqlcopilot.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
public class SqlExecutorService {

    private final JdbcTemplate jdbcTemplate;

    //  converter
    private final ObjectMapper objectMapper = new ObjectMapper();

    // Any write/DDL/DCL keyword, matched as a whole word (\b...\b) so it never
    // false-positives on column names that merely contain these letters as a
    // substring -- e.g. "last_updated" does NOT match \bUPDATE\b, because the
    // underscore is itself a word character, so there's no word boundary
    // between "_" and "update" for \b to land on.
    private static final Pattern FORBIDDEN_KEYWORDS = Pattern.compile(
            "\\b(INSERT|UPDATE|DELETE|DROP|ALTER|TRUNCATE|CREATE|GRANT|REVOKE|MERGE|CALL|EXEC|EXECUTE|COPY|VACUUM|REINDEX|REPLACE|RENAME|LOCK)\\b",
            Pattern.CASE_INSENSITIVE
    );

    //  JdbcTemplate
    public SqlExecutorService(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
        // Belt-and-suspenders: cap how long any single query is allowed to
        // run, so a hallucinated/unbounded query can't hang the connection
        // pool. Doesn't replace the DB-role fix from before -- this is an
        // app-layer guard, not a substitute for a least-privilege DB user.
        this.jdbcTemplate.setQueryTimeout(10);
    }

    // Returns null if the query is safe to run, or a human-readable reason it
    // was blocked. Two checks, both required:
    //   1. Must actually START with SELECT/WITH -- rejects anything that
    //      isn't even attempting to look read-only.
    //   2. Must not contain a write/DDL keyword ANYWHERE in the statement --
    //      this is the one that matters most. Postgres allows *writable*
    //      CTEs: "WITH x AS (DELETE FROM backlog RETURNING *) SELECT * FROM x"
    //      technically starts with WITH and ends with SELECT, passing check
    //      #1, while still deleting every row in backlog. Check #2 is what
    //      actually catches that.
    private String rejectionReasonIfUnsafe(String sql) {
        if (sql == null || sql.isBlank()) {
            return "Empty query.";
        }
        String trimmed = sql.trim();

        String withoutTrailingSemicolon = trimmed.endsWith(";") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        if (withoutTrailingSemicolon.contains(";")) {
            return "Only a single SQL statement is allowed.";
        }

        String upperStart = trimmed.toUpperCase();
        if (!(upperStart.startsWith("SELECT") || upperStart.startsWith("WITH"))) {
            return "Only SELECT queries are allowed.";
        }

        Matcher m = FORBIDDEN_KEYWORDS.matcher(trimmed);
        if (m.find()) {
            return "Query contains a disallowed keyword: " + m.group(1).toUpperCase() + ". Only read-only SELECT queries are permitted.";
        }

        return null;
    }

    @Tool(description = "Executes a valid PostgreSQL query against the database and returns the data rows.")
    public String executeDatabaseQuery(String query) {
        String rejectionReason = rejectionReasonIfUnsafe(query);
        if (rejectionReason != null) {
            System.err.println("BLOCKED unsafe query [" + rejectionReason + "]: " + query);
            return "{\"error\": \"Query blocked for safety: " + rejectionReason.replace("\"", "'") + "\"}";
        }

        try {
            List<Map<String, Object>> results = jdbcTemplate.queryForList(query);

            // 3. Convert to JSON String
            return objectMapper.writeValueAsString(results);

        } catch (Exception e) {
            return "{\"error\": \"Database Error: " + e.getMessage() + "\"}";
        }
    }
}