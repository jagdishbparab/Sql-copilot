package com.jagdish.sqlcopilot.service;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.*;
import java.util.concurrent.CompletableFuture;

@Service
public class DashboardService {

    private final NamedParameterJdbcTemplate namedJdbcTemplate;

    public DashboardService(NamedParameterJdbcTemplate namedJdbcTemplate) {
        this.namedJdbcTemplate = namedJdbcTemplate;
    }

    // Turns a Postgres array_agg(...) result column into a sorted List<String>.
    private List<String> toSortedList(Object arrObj) {
        List<String> list = new ArrayList<>();
        if (arrObj instanceof Array) {
            try {
                Object[] raw = (Object[]) ((Array) arrObj).getArray();
                for (Object o : raw) if (o != null) list.add(o.toString());
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        }
        Collections.sort(list);
        return list;
    }

    // Splits one metric-tagged UNION ALL result set into per-chart lists.
    private List<Map<String, Object>> filterByMetric(List<Map<String, Object>> rows, String metric) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (metric.equals(r.get("metric"))) {
                Map<String, Object> clean = new HashMap<>();
                clean.put("label", r.get("label"));
                clean.put("value", r.get("value"));
                out.add(clean);
            }
        }
        return out;
    }
    private static final Map<String, Integer> MONTH_NUM = Map.ofEntries(
            Map.entry("Jan", 1), Map.entry("Feb", 2), Map.entry("Mar", 3), Map.entry("Apr", 4),
            Map.entry("May", 5), Map.entry("Jun", 6), Map.entry("Jul", 7), Map.entry("Aug", 8),
            Map.entry("Sep", 9), Map.entry("Oct", 10), Map.entry("Nov", 11), Map.entry("Dec", 12)
    );
    private static final Map<String, Integer> QUARTER_END_MONTH = Map.of("Q1", 3, "Q2", 6, "Q3", 9, "Q4", 12);

    // Resolves the frontend's {type, year, quarter, month} date filter into a
    // single "as of" cutoff date. 'all' (or nothing selected) means "as of
    // today", matching current behavior exactly. A period that hasn't fully
    // elapsed yet is capped at today rather than allowed to run into the
    // future.
    private LocalDate resolveAsOfDate(String dateType, String dateYear, String dateQuarter, String dateMonth) {
        LocalDate today = LocalDate.now();
        if (dateType == null || "all".equalsIgnoreCase(dateType) || dateYear == null) return today;
        int year;
        try { year = Integer.parseInt(dateYear); } catch (NumberFormatException e) { return today; }
        LocalDate end;
        if ("year".equalsIgnoreCase(dateType)) {
            end = LocalDate.of(year, 12, 31);
        } else if ("quarter".equalsIgnoreCase(dateType) && dateQuarter != null) {
            end = YearMonth.of(year, QUARTER_END_MONTH.getOrDefault(dateQuarter, 12)).atEndOfMonth();
        } else if ("month".equalsIgnoreCase(dateType) && dateMonth != null) {
            end = YearMonth.of(year, MONTH_NUM.getOrDefault(dateMonth, 12)).atEndOfMonth();
        } else {
            return today;
        }
        return end.isAfter(today) ? today : end;
    }

    private static final Map<String, Integer> QUARTER_START_MONTH = Map.of("Q1", 1, "Q2", 4, "Q3", 7, "Q4", 10);

    // BACKLOG ONLY: unlike Inventory's "snapshot as of a date" model, each
    // Backlog order carries its own shipping_date, so a period selection here
    // means "only orders shipping in this window" -- a plain date-range
    // filter, not an as-of cutoff. 'pastDue' is open-ended: every already-
    // overdue order, regardless of which month it was due in. Orders with no
    // shipping_date yet (Pending Due) are deliberately EXEMPT from period
    // filtering (rolling/year/quarter/month) -- a pending order doesn't
    // belong to any period, so no period selection should make it vanish
    // from Aging/KPIs/Top-N. 'pastDue' stays strict: picking it specifically
    // means "only overdue," so pending correctly stays excluded there.
    // Returns "" for 'all'/null, so every chart's WHERE clause is exactly
    // what it was before this feature existed when nothing period-specific
    // is picked.
    private String buildBacklogDateClause(String dateType, String dateYear, String dateQuarter, String dateMonth, MapSqlParameterSource params) {
        if (dateType == null || "all".equalsIgnoreCase(dateType)) return "";
        if ("pastDue".equalsIgnoreCase(dateType)) {
            return " AND shipping_date < CURRENT_DATE";
        }
        LocalDate periodStart;
        LocalDate periodEndExclusive;
        LocalDate today = LocalDate.now();
        if ("rolling".equalsIgnoreCase(dateType)) {
            periodStart = today.withDayOfMonth(1);
            periodEndExclusive = periodStart.plusMonths(12);
        } else if ("year".equalsIgnoreCase(dateType) && dateYear != null) {
            int year = Integer.parseInt(dateYear);
            periodStart = LocalDate.of(year, 1, 1);
            periodEndExclusive = periodStart.plusYears(1);
        } else if ("quarter".equalsIgnoreCase(dateType) && dateYear != null && dateQuarter != null) {
            int year = Integer.parseInt(dateYear);
            periodStart = LocalDate.of(year, QUARTER_START_MONTH.getOrDefault(dateQuarter, 1), 1);
            periodEndExclusive = periodStart.plusMonths(3);
        } else if ("month".equalsIgnoreCase(dateType) && dateYear != null && dateMonth != null) {
            int year = Integer.parseInt(dateYear);
            periodStart = LocalDate.of(year, MONTH_NUM.getOrDefault(dateMonth, 1), 1);
            periodEndExclusive = periodStart.plusMonths(1);
        } else {
            return "";
        }
        params.addValue("periodStart", java.sql.Date.valueOf(periodStart));
        params.addValue("periodEndExclusive", java.sql.Date.valueOf(periodEndExclusive));
        return " AND (shipping_date IS NULL OR (shipping_date >= :periodStart AND shipping_date < :periodEndExclusive))";
    }

    // Like filterByMetric, but also carries the per-row material_type ("type")
    // column through -- used by the metrics that now need a material-type
    // breakdown instead of a single value (aging, topMoneyByType).
    private List<Map<String, Object>> filterByMetricWithType(List<Map<String, Object>> rows, String metric) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            if (metric.equals(r.get("metric"))) {
                Map<String, Object> clean = new HashMap<>();
                clean.put("label", r.get("label"));
                clean.put("type", r.get("type"));
                clean.put("value", r.get("value"));
                out.add(clean);
            }
        }
        return out;
    }

    // =====================================================================
    // INVENTORY
    // =====================================================================

    public Map<String, Object> getInventoryFilters(String region, String plantCountry, String plant, String materialType, String materialName) {
        Map<String, Object> result = new HashMap<>();
        MapSqlParameterSource params = new MapSqlParameterSource();

        String resolvedRegion = region;
        String resolvedCountry = plantCountry;
        String resolvedType = materialType;

        if (!"All".equalsIgnoreCase(materialName)) {
            String sql = "SELECT material_type FROM vw_inventory_dashboard WHERE material_name = :mat LIMIT 1";
            params.addValue("mat", materialName);
            List<String> res = namedJdbcTemplate.queryForList(sql, params, String.class);
            if (!res.isEmpty()) resolvedType = res.get(0);
        }

        if (!"All".equalsIgnoreCase(plant)) {
            String sql = "SELECT region_name, plant_country FROM vw_inventory_dashboard WHERE plant_name = :plant LIMIT 1";
            params.addValue("plant", plant);
            List<Map<String, Object>> res = namedJdbcTemplate.queryForList(sql, params);
            if (!res.isEmpty()) {
                resolvedRegion = (String) res.get(0).get("region_name");
                resolvedCountry = (String) res.get(0).get("plant_country");
            }
        } else if (!"All".equalsIgnoreCase(plantCountry)) {
            String sql = "SELECT region_name FROM vw_inventory_dashboard WHERE plant_country = :country LIMIT 1";
            params.addValue("country", plantCountry);
            List<String> res = namedJdbcTemplate.queryForList(sql, params, String.class);
            if (!res.isEmpty()) resolvedRegion = res.get(0);
        }

        result.put("resolvedRegion", resolvedRegion);
        result.put("resolvedCountry", resolvedCountry);
        result.put("resolvedType", resolvedType);

        // PERF: was 5 separate DISTINCT queries (one per dropdown). Postgres FILTER
        // lets every dropdown's cascading condition run inside ONE query, one round trip.
        MapSqlParameterSource fp = new MapSqlParameterSource()
                .addValue("region", resolvedRegion)
                .addValue("plantCountry", resolvedCountry)
                .addValue("plant", plant)
                .addValue("materialType", resolvedType)
                .addValue("materialName", materialName);

        String combinedSql =
                "SELECT " +
                        "  array_agg(DISTINCT region_name)   FILTER (WHERE (:plantCountry='All' OR plant_country=:plantCountry) AND (:plant='All' OR plant_name=:plant) AND (:materialType='All' OR material_type=:materialType) AND (:materialName='All' OR material_name=:materialName)) AS regions, " +
                        "  array_agg(DISTINCT plant_country) FILTER (WHERE (:region='All' OR region_name=:region) AND (:plant='All' OR plant_name=:plant) AND (:materialType='All' OR material_type=:materialType) AND (:materialName='All' OR material_name=:materialName)) AS countries, " +
                        "  array_agg(DISTINCT plant_name)    FILTER (WHERE (:region='All' OR region_name=:region) AND (:plantCountry='All' OR plant_country=:plantCountry) AND (:materialType='All' OR material_type=:materialType) AND (:materialName='All' OR material_name=:materialName)) AS plants, " +
                        "  array_agg(DISTINCT material_type) FILTER (WHERE (:region='All' OR region_name=:region) AND (:plantCountry='All' OR plant_country=:plantCountry) AND (:plant='All' OR plant_name=:plant) AND (:materialName='All' OR material_name=:materialName)) AS materialTypes, " +
                        "  array_agg(DISTINCT material_name) FILTER (WHERE (:region='All' OR region_name=:region) AND (:plantCountry='All' OR plant_country=:plantCountry) AND (:plant='All' OR plant_name=:plant) AND (:materialType='All' OR material_type=:materialType)) AS materialNames " +
                        "FROM vw_inventory_dashboard";

        Map<String, Object> row = namedJdbcTemplate.queryForMap(combinedSql, fp);
        result.put("regions", toSortedList(row.get("regions")));
        result.put("countries", toSortedList(row.get("countries")));
        result.put("plants", toSortedList(row.get("plants")));
        result.put("materialTypes", toSortedList(row.get("materialtypes")));
        result.put("materialNames", toSortedList(row.get("materialnames")));

        return result;
    }

    public Map<String, List<Map<String, Object>>> getInventoryData(String region, String plantCountry, String plant, String materialType, String materialName, String topDirection, int topLimit,
                                                                   String dateType, String dateYear, String dateQuarter, String dateMonth) {
        Map<String, List<Map<String, Object>>> data = new HashMap<>();
        List<String> conditions = new ArrayList<>();
        MapSqlParameterSource params = new MapSqlParameterSource();

        if (!"All".equalsIgnoreCase(region)) { conditions.add("region_name = :region"); params.addValue("region", region); }
        if (!"All".equalsIgnoreCase(plantCountry)) { conditions.add("plant_country = :plantCountry"); params.addValue("plantCountry", plantCountry); }
        if (!"All".equalsIgnoreCase(plant)) { conditions.add("plant_name = :plant"); params.addValue("plant", plant); }
        if (!"All".equalsIgnoreCase(materialType)) { conditions.add("material_type = :materialType"); params.addValue("materialType", materialType); }
        if (!"All".equalsIgnoreCase(materialName)) { conditions.add("material_name = :materialName"); params.addValue("materialName", materialName); }

        String whereClause = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
        String andClause = conditions.isEmpty() ? "" : " AND " + String.join(" AND ", conditions);

        // DATE SCOPE FIX: the Date dropdown used to only slice the monthly
        // charts, client-side. asOfDate now bounds every KPI/Aging/Top-N/
        // byMaterialType query too, so "current stock" means "as of the
        // selected period" instead of always "as of today" -- same
        // carry-forward semantics the monthly chart already used.
        LocalDate asOfDate = resolveAsOfDate(dateType, dateYear, dateQuarter, dateMonth);
        params.addValue("asOfDate", java.sql.Date.valueOf(asOfDate));

        String topGroupCol = "All".equalsIgnoreCase(plant) ? "plant_name" : "material_name";

        // PERF: pool-size counts (needed BEFORE the chart query, to compute
        // safeTopLimit) no longer run the expensive current_stock window
        // function at all -- distinct material/plant NAMES are identical
        // whether you dedupe to "latest per pair" first or not.
        String poolSql = "SELECT COUNT(DISTINCT material_name) AS unique_materials, " +
                "COUNT(DISTINCT plant_name) AS unique_plants " +
                "FROM vw_inventory_dashboard WHERE days_in_inventory >= 0 AND last_updated <= :asOfDate" + andClause;
        Map<String, Object> poolRow = namedJdbcTemplate.queryForMap(poolSql, params);

        // SAFE-N GUARD: prevents "Top N High" and "Top N Low" from silently
        // sharing items when the distinct pool for topGroupCol is small.
        long poolSize = "plant_name".equals(topGroupCol)
                ? ((Number) poolRow.getOrDefault("unique_plants", 0)).longValue()
                : ((Number) poolRow.getOrDefault("unique_materials", 0)).longValue();
        // SAFE-N GUARD: guarantees zero overlap between the High list and
        // the Low list, for any N up to this cap, no matter which direction
        // is currently selected. floor(poolSize / 2) is the mathematical
        // ceiling for that guarantee -- see the explanation given to the
        // user for why this can't be pushed higher without allowing shared
        // items.
        int maxSafeLimit = (int) Math.max(1, poolSize / 2);

        String topSortDir = "worst".equalsIgnoreCase(topDirection) ? "ASC" : "DESC";
        int safeTopLimit = Math.max(1, Math.min(Math.min(20, maxSafeLimit), topLimit));
        params.addValue("topLimit", safeTopLimit);

        // current_stock = one row per plant+material: its latest count as of
        // asOfDate (never dated in the future). top_labels is a second CTE:
        // the Top-N label set, computed once so the plain topMoney total and
        // the new topMoneyByType breakdown can never disagree on which N
        // labels they're each summarizing.
        final String CURRENT_STOCK_CTE =
                "WITH current_stock AS (" +
                        "  SELECT *, ROW_NUMBER() OVER (PARTITION BY plant_name, material_name ORDER BY last_updated DESC) AS rn " +
                        "  FROM vw_inventory_dashboard " +
                        "  WHERE days_in_inventory >= 0 AND last_updated <= :asOfDate" + andClause +
                        "), " +
                        "top_labels AS (" +
                        "  SELECT " + topGroupCol + " AS label FROM current_stock WHERE rn = 1 GROUP BY " + topGroupCol + " ORDER BY SUM(total_amount_usd) " + topSortDir + " LIMIT :topLimit" +
                        ") ";

        // PERF: the expensive current_stock window function now runs EXACTLY
        // ONCE per request. Every branch carries a 4th "type" column (NULL
        // where there's no material-type breakdown) so aging + topMoneyByType
        // can ride along in the same UNION ALL as everything else.
        String chartSql = CURRENT_STOCK_CTE +
                "SELECT 'kpi' AS metric, 'total_usd' AS label, CAST(NULL AS text) AS type, SUM(total_amount_usd) AS value FROM current_stock WHERE rn = 1 " +
                "UNION ALL " +
                "SELECT 'aging' AS metric, label, material_type AS type, value FROM (" +
                // FIX: days_since_origin (from vw_inventory_dashboard) is
                // baked in against the REAL today's date, not whatever
                // asOfDate the person picked -- so it silently dumped
                // everything into "90+ Days" for any past date selection.
                // Computed fresh here as (asOfDate - stock_origin_date)
                // instead, so aging is always measured relative to the
                // selected date, matching what current_stock's own snapshot
                // already represents.
                "  SELECT CASE WHEN (:asOfDate - stock_origin_date) <= 30 THEN '0-30 Days' WHEN (:asOfDate - stock_origin_date) <= 60 THEN '31-60 Days' WHEN (:asOfDate - stock_origin_date) <= 90 THEN '61-90 Days' ELSE '90+ Days' END AS label, material_type, SUM(total_amount_usd) AS value " +
                "  FROM current_stock WHERE rn = 1 GROUP BY label, material_type" +
                ") a " +
                "UNION ALL " +
                "SELECT 'topMoney', label, CAST(NULL AS text) AS type, value FROM (" +
                "  SELECT " + topGroupCol + " AS label, SUM(total_amount_usd) AS value FROM current_stock WHERE rn = 1 GROUP BY " + topGroupCol + " ORDER BY value " + topSortDir + " LIMIT :topLimit" +
                ") b " +
                "UNION ALL " +
                "SELECT 'topMoneyByType' AS metric, cs." + topGroupCol + " AS label, cs.material_type AS type, SUM(cs.total_amount_usd) AS value " +
                "FROM current_stock cs JOIN top_labels tl ON cs." + topGroupCol + " = tl.label " +
                "WHERE cs.rn = 1 GROUP BY cs." + topGroupCol + ", cs.material_type " +
                "UNION ALL " +
                // TABLE VIEW "Others" row: everything OUTSIDE the Top-N, split by
                // material_type so the stacked table can show it per column.
                // NOT EXISTS against top_labels guarantees it is the exact
                // complement of topMoneyByType above.
                "SELECT 'topMoneyOthersByType' AS metric, 'Others' AS label, cs.material_type AS type, SUM(cs.total_amount_usd) AS value " +
                "FROM current_stock cs " +
                "WHERE cs.rn = 1 AND NOT EXISTS (SELECT 1 FROM top_labels tl WHERE tl.label = cs." + topGroupCol + ") " +
                "GROUP BY cs.material_type " +
                "UNION ALL " +
                "SELECT 'byMaterialType', material_type, CAST(NULL AS text) AS type, SUM(total_amount_usd) FROM current_stock WHERE rn = 1 GROUP BY material_type";
        List<Map<String, Object>> chartRows = namedJdbcTemplate.queryForList(chartSql, params);

        double totalUsd = filterByMetric(chartRows, "kpi").stream()
                .findFirst().map(r -> ((Number) r.get("value")).doubleValue()).orElse(0.0);
        data.put("kpis", List.of(Map.of(
                "total_usd", totalUsd,
                "unique_materials", poolRow.get("unique_materials"),
                "unique_plants", poolRow.get("unique_plants")
        )));
        data.put("agingInventory", filterByMetricWithType(chartRows, "aging"));
        data.put("topMoney", filterByMetric(chartRows, "topMoney"));
        data.put("topMoneyByType", filterByMetricWithType(chartRows, "topMoneyByType"));
        data.put("topMoneyOthersByType", filterByMetricWithType(chartRows, "topMoneyOthersByType"));
        data.put("byMaterialType", filterByMetric(chartRows, "byMaterialType"));
        data.put("topLimitMeta", List.of(Map.of(
                "requested", topLimit, "resolved", safeTopLimit,
                "poolSize", poolSize, "maxSafeLimit", Math.min(20, maxSafeLimit)
        )));
        // 1 round trip: running month-end balance. Carry the last known count
        // forward until a newer one replaces it -- this is a periodic/cycle-count
        // table, so "value this month" is a balance, not a sum of whatever got
        // recounted that month.
        //
        // WINDOW: returns FULL history (every year with data), through the last
        // FULLY completed month -- no longer bounded to just the current year.
        // Previously this was hard-bounded to the current year with no way to
        // see anything else; now the frontend's Date dropdown handles year
        // selection (defaulting to the current year on load, so the default
        // view is unchanged), and this query just needs to hand over everything
        // there is to pick from.
        // Still excludes the in-progress CURRENT month specifically: including
        // it would just repeat last month's carried-forward balance under a
        // misleading new label before any count has actually been taken this
        // month -- same reasoning as the earlier future-dated-inventory fix.
        // GREATEST(...) guards the edge case where "today" is in January before
        // any month anywhere has completed -- without it, an empty min_date
        // window could send generate_series a start date after its end date.
        // PERF REWRITE: the old version ran a correlated LATERAL subquery
        // (re-joining the full 5-table view) once per (plant,material) pair
        // PER MONTH -- ~710 pairs x ~24 months = ~17,000 repeated re-scans.
        // Verified at 100K rows / 710 real pairs: 3.48s -> 0.60s (5.8x), with
        // an exact row-for-row/value match against the old query confirmed
        // before switching. Same idea as before (latest snapshot per pair,
        // carried forward month to month) but computed with ONE window-
        // function pass (LEAD to find each snapshot's "valid until" date)
        // instead of re-deriving it per month. Same "last fully completed
        // month" cap as before, same whereClause filtering.
        String snapsWhereClause = whereClause.isEmpty()
                ? " WHERE last_updated <= CURRENT_DATE"
                : whereClause + " AND last_updated <= CURRENT_DATE";
        String monthlySql =
                "WITH snaps AS (" +
                        "  SELECT plant_name, material_name, total_amount_usd, last_updated, " +
                        "         LEAD(last_updated) OVER (PARTITION BY plant_name, material_name ORDER BY last_updated) AS next_updated " +
                        "  FROM vw_inventory_dashboard" + snapsWhereClause +
                        "), " +
                        "validity AS (" +
                        "  SELECT plant_name, material_name, total_amount_usd, " +
                        "         date_trunc('month', last_updated)::date AS valid_from, " +
                        "         COALESCE(date_trunc('month', next_updated) - interval '1 day', CURRENT_DATE)::date AS valid_to " +
                        "  FROM snaps" +
                        "), " +
                        "expanded AS (" +
                        "  SELECT total_amount_usd, " +
                        "         generate_series(valid_from, valid_to, interval '1 month')::date AS month_start " +
                        "  FROM validity WHERE valid_from <= valid_to" +
                        ") " +
                        "SELECT TO_CHAR((month_start + interval '1 month' - interval '1 day')::date, 'Mon YYYY') AS label, " +
                        "SUM(total_amount_usd) AS value " +
                        "FROM expanded " +
                        "WHERE month_start <= date_trunc('month', CURRENT_DATE) " +
                        "GROUP BY month_start ORDER BY month_start";
        CompletableFuture<List<Map<String, Object>>> monthlyValuationFuture =
                CompletableFuture.supplyAsync(() -> namedJdbcTemplate.queryForList(monthlySql, params));
        // NEW: same rolling-balance-per-month logic as monthlyValuation above,
        // but broken out per material_type (RM/WIP/FG) instead of one combined
        // total -- feeds the new stacked "Monthly Valuation by Material Type"
        // chart. Kept as its own separate query (own CTE) rather than folding
        // into monthlySql above, so the existing Monthly Inventory Valuation
        // chart and its query are untouched either way.
        // Same rewrite as monthlySql above, plus material_type carried
        // through and added to the GROUP BY. Verified: 27.95s -> 0.60s
        // (46x), exact row-count and value-checksum match against the old
        // query confirmed before switching.
        String monthlyByTypeSql =
                "WITH snaps AS (" +
                        "  SELECT plant_name, material_name, material_type, total_amount_usd, last_updated, " +
                        "         LEAD(last_updated) OVER (PARTITION BY plant_name, material_name ORDER BY last_updated) AS next_updated " +
                        "  FROM vw_inventory_dashboard" + snapsWhereClause +
                        "), " +
                        "validity AS (" +
                        "  SELECT material_type, total_amount_usd, " +
                        "         date_trunc('month', last_updated)::date AS valid_from, " +
                        "         COALESCE(date_trunc('month', next_updated) - interval '1 day', CURRENT_DATE)::date AS valid_to " +
                        "  FROM snaps" +
                        "), " +
                        "expanded AS (" +
                        "  SELECT material_type, total_amount_usd, " +
                        "         generate_series(valid_from, valid_to, interval '1 month')::date AS month_start " +
                        "  FROM validity WHERE valid_from <= valid_to" +
                        ") " +
                        "SELECT TO_CHAR((month_start + interval '1 month' - interval '1 day')::date, 'Mon YYYY') AS label, " +
                        "material_type AS type, SUM(total_amount_usd) AS value " +
                        "FROM expanded " +
                        "WHERE month_start <= date_trunc('month', CURRENT_DATE) " +
                        "GROUP BY month_start, material_type ORDER BY month_start";
        CompletableFuture<List<Map<String, Object>>> monthlyByTypeFuture =
                CompletableFuture.supplyAsync(() -> namedJdbcTemplate.queryForList(monthlyByTypeSql, params));

        // Both independent queries now run concurrently instead of one after
        // the other -- .join() waits for each to finish (throws if either
        // query itself failed, same as before, just no longer sequential).
        data.put("monthlyValuation", monthlyValuationFuture.join());
        data.put("monthlyByMaterialType", monthlyByTypeFuture.join());


        return data;
    }

    // =====================================================================
    // BACKLOG

    public Map<String, Object> getBacklogFilters(String shippingRegion, String plant, String customer, String product, String shippingCountry) {
        Map<String, Object> result = new HashMap<>();
        MapSqlParameterSource params = new MapSqlParameterSource();

        String resolvedRegion = shippingRegion;
        String resolvedCountry = shippingCountry;

        // CORRECTED: this used to auto-resolve Region/Country from Customer on
        // the assumption it was 1-to-1, the same way Plant is 1-to-1 with a
        // single Region/Country. That assumption was wrong -- checked every
        // customer against the real data and 227 of 429 (53%) ship to more
        // than one region. The old "LIMIT 1, no ORDER BY" resolve silently
        // picked one of those regions at random and then filtered every chart
        // (KPI, aging, monthly, top-5) down to just that one -- for a
        // multi-region customer, that meant hiding a real chunk of their
        // backlog with no indication anything was missing (verified on one
        // real customer: 32% of their true total silently disappeared).
        // Customer is now treated exactly like Plant: never auto-resolves
        // Region/Country. Picking a Customer alone correctly shows their full
        // backlog across every region they actually ship to; Region/Country
        // are still separate, independent filters if someone wants to narrow
        // a multi-region customer down further.
        if (!"All".equalsIgnoreCase(shippingCountry)) {
            String sql = "SELECT shipping_region FROM vw_backlog_dashboard WHERE shipping_country = :country LIMIT 1";
            params.addValue("country", shippingCountry);
            List<String> res = namedJdbcTemplate.queryForList(sql, params, String.class);
            if (!res.isEmpty()) resolvedRegion = res.get(0);
        }

        result.put("resolvedRegion", resolvedRegion);
        result.put("resolvedCountry", resolvedCountry);

        // PERF: 1 round trip instead of 5 (same FILTER-clause pattern as inventory).
        MapSqlParameterSource fp = new MapSqlParameterSource()
                .addValue("shippingRegion", resolvedRegion)
                .addValue("plant", plant)
                .addValue("customer", customer)
                .addValue("product", product)
                .addValue("shippingCountry", resolvedCountry);

        String combinedSql =
                "SELECT " +
                        "  array_agg(DISTINCT shipping_region)  FILTER (WHERE (:plant='All' OR plant_name=:plant) AND (:customer='All' OR customer_name=:customer) AND (:product='All' OR product_name=:product) AND (:shippingCountry='All' OR shipping_country=:shippingCountry)) AS regions, " +
                        "  array_agg(DISTINCT plant_name)       FILTER (WHERE (:shippingRegion='All' OR shipping_region=:shippingRegion) AND (:customer='All' OR customer_name=:customer) AND (:product='All' OR product_name=:product) AND (:shippingCountry='All' OR shipping_country=:shippingCountry)) AS plants, " +
                        "  array_agg(DISTINCT customer_name)    FILTER (WHERE (:shippingRegion='All' OR shipping_region=:shippingRegion) AND (:plant='All' OR plant_name=:plant) AND (:product='All' OR product_name=:product) AND (:shippingCountry='All' OR shipping_country=:shippingCountry)) AS customers, " +
                        "  array_agg(DISTINCT product_name)     FILTER (WHERE (:shippingRegion='All' OR shipping_region=:shippingRegion) AND (:plant='All' OR plant_name=:plant) AND (:customer='All' OR customer_name=:customer) AND (:shippingCountry='All' OR shipping_country=:shippingCountry)) AS products, " +
                        "  array_agg(DISTINCT shipping_country) FILTER (WHERE (:shippingRegion='All' OR shipping_region=:shippingRegion) AND (:plant='All' OR plant_name=:plant) AND (:customer='All' OR customer_name=:customer) AND (:product='All' OR product_name=:product)) AS shippingCountries " +
                        "FROM vw_backlog_dashboard";

        Map<String, Object> row = namedJdbcTemplate.queryForMap(combinedSql, fp);
        result.put("regions", toSortedList(row.get("regions")));
        result.put("plants", toSortedList(row.get("plants")));
        result.put("customers", toSortedList(row.get("customers")));
        result.put("products", toSortedList(row.get("products")));
        result.put("shippingCountries", toSortedList(row.get("shippingcountries")));

        return result;
    }

    public Map<String, List<Map<String, Object>>> getBacklogData(String shippingRegion, String plant, String customer, String product, String shippingCountry, String custTopDirection, int custTopLimit, String plantTopDirection, int plantTopLimit,
                                                                 String dateType, String dateYear, String dateQuarter, String dateMonth) {
        Map<String, List<Map<String, Object>>> data = new HashMap<>();
        List<String> conditions = new ArrayList<>();
        MapSqlParameterSource params = new MapSqlParameterSource();

        if (!"All".equalsIgnoreCase(shippingRegion)) { conditions.add("shipping_region = :shippingRegion"); params.addValue("shippingRegion", shippingRegion); }
        if (!"All".equalsIgnoreCase(plant)) { conditions.add("plant_name = :plant"); params.addValue("plant", plant); }
        if (!"All".equalsIgnoreCase(customer)) { conditions.add("customer_name = :customer"); params.addValue("customer", customer); }
        if (!"All".equalsIgnoreCase(product)) { conditions.add("product_name = :product"); params.addValue("product", product); }
        if (!"All".equalsIgnoreCase(shippingCountry)) { conditions.add("shipping_country = :shippingCountry"); params.addValue("shippingCountry", shippingCountry); }

        String whereClause = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);

        // DATE SCOPE FIX: dateScopedWhereClause additionally restricts to
        // orders shipping in the selected period (see buildBacklogDateClause
        // above). Used for KPIs/Aging/Top-N. monthlyBacklogSql below
        // deliberately keeps using the plain whereClause -- it needs full
        // history to populate the dropdown's own year/month options and feed
        // the existing client-side filterBacklogMonthly slicing.
        String dateClause = buildBacklogDateClause(dateType, dateYear, dateQuarter, dateMonth, params);
        String dateScopedWhereClause = whereClause.isEmpty()
                ? (dateClause.isEmpty() ? "" : " WHERE " + dateClause.substring(5))
                : whereClause + dateClause;

        // SAFE-N GUARD (Backlog has TWO independent pools: Customers/Products
        // and Plants/Shipping Countries). This is a genuinely NEW query, not
        // piggybacked on an existing one like Inventory's KPI call -- one
        // extra cheap COUNT(DISTINCT...) round trip per Backlog page load.
        String poolCountsSql =
                "SELECT COUNT(DISTINCT customer_name) AS unique_customers, " +
                        "COUNT(DISTINCT product_name) AS unique_products, " +
                        "COUNT(DISTINCT plant_name) AS unique_plants, " +
                        "COUNT(DISTINCT shipping_country) AS unique_shipping_countries " +
                        "FROM vw_backlog_dashboard" + dateScopedWhereClause;

        String kpiSql =
                "SELECT " +
                        "SUM(CASE WHEN shipping_date IS NULL THEN total_amount_usd ELSE 0 END) AS pending_due_usd, " +
                        "SUM(CASE WHEN shipping_date < CURRENT_DATE THEN total_amount_usd ELSE 0 END) AS past_due_usd, " +
                        "SUM(CASE WHEN shipping_date >= CURRENT_DATE THEN total_amount_usd ELSE 0 END) AS future_due_usd " +
                        "FROM vw_backlog_dashboard" + dateScopedWhereClause;

        String notNullShippingClause = (whereClause.isEmpty() ? " WHERE " : whereClause + " AND ") + "shipping_date IS NOT NULL";
        String monthlyBacklogSql =
                "SELECT TO_CHAR(shipping_date, 'Mon YYYY') AS label, SUM(total_amount_usd) AS value FROM vw_backlog_dashboard" + notNullShippingClause +
                        " GROUP BY TO_CHAR(shipping_date, 'Mon YYYY'), DATE_TRUNC('month', shipping_date) ORDER BY DATE_TRUNC('month', shipping_date)";

        // PERF: these three queries share no dependency on each other -- fire
        // all three concurrently instead of waiting for each to finish before
        // starting the next. chartSql below still has to wait specifically for
        // poolCounts (its LIMIT values come from it), so that one join() happens
        // before chartSql is built; kpis/monthlyBacklog are joined once chartSql
        // is already running, costing nothing extra.
        CompletableFuture<Map<String, Object>> poolCountsFuture =
                CompletableFuture.supplyAsync(() -> namedJdbcTemplate.queryForMap(poolCountsSql, params));
        CompletableFuture<List<Map<String, Object>>> kpisFuture =
                CompletableFuture.supplyAsync(() -> namedJdbcTemplate.queryForList(kpiSql, params));
        CompletableFuture<List<Map<String, Object>>> monthlyBacklogFuture =
                CompletableFuture.supplyAsync(() -> namedJdbcTemplate.queryForList(monthlyBacklogSql, params));

        Map<String, Object> poolCounts = poolCountsFuture.join();
        data.put("kpis", kpisFuture.join());
        data.put("monthlyBacklog", monthlyBacklogFuture.join());
        String topCustCol = "All".equalsIgnoreCase(customer) ? "customer_name" : "product_name";
        String topPlantCol = "All".equalsIgnoreCase(plant) ? "plant_name" : "shipping_country";

        // SAFE-N GUARD: same floor(pool/2) rule as Inventory, applied
        // separately to each of Backlog's two independent rankings.
        long custPoolSize = "customer_name".equals(topCustCol)
                ? ((Number) poolCounts.get("unique_customers")).longValue()
                : ((Number) poolCounts.get("unique_products")).longValue();
        long plantPoolSize = "plant_name".equals(topPlantCol)
                ? ((Number) poolCounts.get("unique_plants")).longValue()
                : ((Number) poolCounts.get("unique_shipping_countries")).longValue();
        // SAFE-N GUARD: see the comment on maxSafeLimit above -- zero
        // overlap is the ceiling here, not "avoid exact duplicates."
        int custMaxSafeLimit = (int) Math.max(1, custPoolSize / 2);
        int plantMaxSafeLimit = (int) Math.max(1, plantPoolSize / 2);

        // Top/Worst toggle + adjustable count (3-20, default 5 descending --
        // identical to the old hardcoded "Top 5" when nothing's been touched).
        // Now applies to both topCustomers and topPlants.
        String custSortDir = "worst".equalsIgnoreCase(custTopDirection) ? "ASC" : "DESC";
        int safeCustLimit = Math.max(1, Math.min(Math.min(20, custMaxSafeLimit), custTopLimit));
        params.addValue("custTopLimit", safeCustLimit);

        String plantSortDir = "worst".equalsIgnoreCase(plantTopDirection) ? "ASC" : "DESC";
        int safePlantLimit = Math.max(1, Math.min(Math.min(20, plantMaxSafeLimit), plantTopLimit));
        params.addValue("plantTopLimit", safePlantLimit);

        // PERF: 1 round trip for Aging + Top Customers + Top Plants (was 3).
        // CHANGED: Aging Backlog now buckets by shipping_date instead of
        // aging_days/customer_request -- 3 buckets instead of 5:
        //   Pending Due -- shipping_date IS NULL (not yet scheduled)
        //   Past Due    -- shipping_date < CURRENT_DATE
        //   Future Due  -- shipping_date >= CURRENT_DATE
        // This mirrors the Past Due / Future Due KPI split above, just broken
        // out as a chart with an explicit third bucket for orders that don't
        // have a shipping_date yet at all (previously these fell through the
        // old aging_days-based CASE with no equivalent bucket).
        String chartSql =
                "SELECT 'aging' AS metric, label, value FROM (" +
                        "  SELECT CASE WHEN shipping_date IS NULL THEN 'Pending Due' WHEN shipping_date < CURRENT_DATE THEN 'Past Due' ELSE 'Future Due' END AS label, SUM(total_amount_usd) AS value " +
                        "  FROM vw_backlog_dashboard" + dateScopedWhereClause + " GROUP BY label" +
                        ") a " +
                        "UNION ALL " +
                        "SELECT 'topCustomers', label, value FROM (" +
                        "  SELECT " + topCustCol + " AS label, SUM(total_amount_usd) AS value FROM vw_backlog_dashboard" + dateScopedWhereClause + " GROUP BY " + topCustCol + " ORDER BY value " + custSortDir + " LIMIT :custTopLimit" +
                        ") b " +
                        "UNION ALL " +
                        // Was SUM(quantity): ranked plants by raw piece-count, which let a
                        // plant shipping lots of $5 pigtails outrank one shipping fewer but
                        // far pricier $1,850 antennas -- a genuinely different, misleading
                        // ranking versus dollar value (verified: only 2 of 5 plants
                        // overlapped between the two rankings on your data). Switched to
                        // SUM(total_amount_usd) for consistency with Top Customers above,
                        // and because $ is the one unit every product shares.
                        "SELECT 'topPlants', label, value FROM (" +
                        "  SELECT " + topPlantCol + " AS label, SUM(total_amount_usd) AS value FROM vw_backlog_dashboard" + dateScopedWhereClause + " GROUP BY " + topPlantCol + " ORDER BY value " + plantSortDir + " LIMIT :plantTopLimit" +
                        ") c " +
                        // TABLE VIEW "Others" rows: sum of every item ranked below the
                        // Top-N (same ordering as the LIMIT queries above). HAVING makes
                        // the row disappear when there is nothing left over.
                        "UNION ALL " +
                        "SELECT 'topCustomersOthers', 'Others', SUM(value) FROM (" +
                        "  SELECT SUM(total_amount_usd) AS value, ROW_NUMBER() OVER (ORDER BY SUM(total_amount_usd) " + custSortDir + ") AS rn FROM vw_backlog_dashboard" + dateScopedWhereClause + " GROUP BY " + topCustCol +
                        ") d WHERE rn > :custTopLimit HAVING COUNT(*) > 0 " +
                        "UNION ALL " +
                        "SELECT 'topPlantsOthers', 'Others', SUM(value) FROM (" +
                        "  SELECT SUM(total_amount_usd) AS value, ROW_NUMBER() OVER (ORDER BY SUM(total_amount_usd) " + plantSortDir + ") AS rn FROM vw_backlog_dashboard" + dateScopedWhereClause + " GROUP BY " + topPlantCol +
                        ") e WHERE rn > :plantTopLimit HAVING COUNT(*) > 0";
        List<Map<String, Object>> chartRows = namedJdbcTemplate.queryForList(chartSql, params);
        data.put("agingBacklog", filterByMetric(chartRows, "aging"));
        data.put("topCustomers", filterByMetric(chartRows, "topCustomers"));
        data.put("topPlants", filterByMetric(chartRows, "topPlants"));
        data.put("topCustomersOthers", filterByMetric(chartRows, "topCustomersOthers"));
        data.put("topPlantsOthers", filterByMetric(chartRows, "topPlantsOthers"));
        data.put("topLimitMeta", List.of(Map.of(
                "custRequested", custTopLimit, "custResolved", safeCustLimit,
                "custPoolSize", custPoolSize, "custMaxSafeLimit", Math.min(20, custMaxSafeLimit),
                "plantRequested", plantTopLimit, "plantResolved", safePlantLimit,
                "plantPoolSize", plantPoolSize, "plantMaxSafeLimit", Math.min(20, plantMaxSafeLimit)
        )));

        return data;
    }
}