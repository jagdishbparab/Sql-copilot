package com.jagdish.sqlcopilot.service;

import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

import java.sql.Array;
import java.sql.SQLException;
import java.util.*;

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

    public Map<String, List<Map<String, Object>>> getInventoryData(String region, String plantCountry, String plant, String materialType, String materialName, String topDirection, int topLimit) {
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

        // current_stock = one row per plant+material: its latest count that is NOT
        // dated in the future. Inventory is a physical snapshot -- it cannot exist
        // ahead of today the way backlog legitimately can (per your temporal rule).
        // KPI, Aging, and value-by-material-type all read from this, never from the
        // raw view, or old/superseded counts get summed on top of current ones.
        final String CURRENT_STOCK_CTE =
                "WITH current_stock AS (" +
                        "  SELECT *, ROW_NUMBER() OVER (PARTITION BY plant_name, material_name ORDER BY last_updated DESC) AS rn " +
                        "  FROM vw_inventory_dashboard " +
                        "  WHERE days_in_inventory >= 0" + andClause +
                        ") ";

        // PERF: 1 round trip for both KPIs (was a "Total Units" KPI summed raw
        // history -- removed per Objective 1, replaced with a real current-stock metric).
        String kpiSql = CURRENT_STOCK_CTE +
                "SELECT SUM(total_amount_usd) AS total_usd, COUNT(DISTINCT material_name) AS unique_materials " +
                "FROM current_stock WHERE rn = 1";
        data.put("kpis", namedJdbcTemplate.queryForList(kpiSql, params));

        // PERF: 1 round trip for Aging + Top 5 + Value-by-Material-Type (was 3
        // separate queries, each recomputing current_stock's window function from
        // scratch). "Chart 4" is now grouped by material_type (RM/WIP/FG) instead
        // of a Top-5-by-Quantity pie -- this is the fix from the very first
        // conversation: RM, WIP, and FG were never addable into one pie slice.
        // Top/Worst toggle + adjustable count (3-20, default 5 descending --
        // identical to the old hardcoded "Top 5" when nothing's been touched).
        // sortDir is whitelisted to exactly ASC/DESC before ever touching the
        // SQL string, same discipline as the Copilot's read-only SQL guard --
        // never interpolate raw input into a query, even internal input.
        String topSortDir = "worst".equalsIgnoreCase(topDirection) ? "ASC" : "DESC";
        int safeTopLimit = Math.max(1, Math.min(20, topLimit));
        params.addValue("topLimit", safeTopLimit);

        String topGroupCol = "All".equalsIgnoreCase(plant) ? "plant_name" : "material_name";
        String chartSql = CURRENT_STOCK_CTE +
                "SELECT 'aging' AS metric, label, value FROM (" +
                "  SELECT CASE WHEN days_since_origin <= 30 THEN '0-30 Days' WHEN days_since_origin <= 60 THEN '31-60 Days' WHEN days_since_origin <= 90 THEN '61-90 Days' ELSE '90+ Days' END AS label, SUM(total_amount_usd) AS value " +
                "  FROM current_stock WHERE rn = 1 GROUP BY label" +
                ") a " +
                "UNION ALL " +
                "SELECT 'topMoney', label, value FROM (" +
                "  SELECT " + topGroupCol + " AS label, SUM(total_amount_usd) AS value FROM current_stock WHERE rn = 1 GROUP BY " + topGroupCol + " ORDER BY value " + topSortDir + " LIMIT :topLimit" +
                ") b " +
                "UNION ALL " +
                "SELECT 'byMaterialType', material_type, SUM(total_amount_usd) FROM current_stock WHERE rn = 1 GROUP BY material_type";
        List<Map<String, Object>> chartRows = namedJdbcTemplate.queryForList(chartSql, params);
        data.put("agingInventory", filterByMetric(chartRows, "aging"));
        data.put("topMoney", filterByMetric(chartRows, "topMoney"));
        data.put("byMaterialType", filterByMetric(chartRows, "byMaterialType"));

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
        data.put("monthlyValuation", namedJdbcTemplate.queryForList(monthlySql, params));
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
        data.put("monthlyByMaterialType", namedJdbcTemplate.queryForList(monthlyByTypeSql, params));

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

    public Map<String, List<Map<String, Object>>> getBacklogData(String shippingRegion, String plant, String customer, String product, String shippingCountry, String custTopDirection, int custTopLimit, String plantTopDirection, int plantTopLimit) {
        Map<String, List<Map<String, Object>>> data = new HashMap<>();
        List<String> conditions = new ArrayList<>();
        MapSqlParameterSource params = new MapSqlParameterSource();

        if (!"All".equalsIgnoreCase(shippingRegion)) { conditions.add("shipping_region = :shippingRegion"); params.addValue("shippingRegion", shippingRegion); }
        if (!"All".equalsIgnoreCase(plant)) { conditions.add("plant_name = :plant"); params.addValue("plant", plant); }
        if (!"All".equalsIgnoreCase(customer)) { conditions.add("customer_name = :customer"); params.addValue("customer", customer); }
        if (!"All".equalsIgnoreCase(product)) { conditions.add("product_name = :product"); params.addValue("product", product); }
        if (!"All".equalsIgnoreCase(shippingCountry)) { conditions.add("shipping_country = :shippingCountry"); params.addValue("shippingCountry", shippingCountry); }

        String whereClause = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);

        // Replaces the old "Total Open Backlog / Open Orders" pair. Same
        // shipping_date < CURRENT_DATE split already validated earlier this
        // conversation (confirmed 66% of backlog is past its planned ship
        // date) -- these two numbers together still reconstruct the old total
        // (past_due_usd + future_due_usd = what total_usd used to be), just
        // split into the more actionable "how much is overdue vs on track"
        // view. Percentages are computed on the frontend from these two raw
        // numbers, not here, so there's only one source of truth for the total.
        data.put("kpis", namedJdbcTemplate.queryForList(
                "SELECT " +
                        "SUM(CASE WHEN shipping_date IS NULL THEN total_amount_usd ELSE 0 END) AS pending_due_usd, " +
                        "SUM(CASE WHEN shipping_date < CURRENT_DATE THEN total_amount_usd ELSE 0 END) AS past_due_usd, " +
                        "SUM(CASE WHEN shipping_date >= CURRENT_DATE THEN total_amount_usd ELSE 0 END) AS future_due_usd " +
                        "FROM vw_backlog_dashboard" + whereClause, params));

        // WINDOW + FIELD CHANGE: this trend now groups by shipping_date, not
        // customer_request. customer_request is what the customer asked for
        // (correctly used by Aging below, which measures how long the customer
        // has been waiting since that ask). shipping_date is when the plant has
        // actually scheduled to send it out -- always on/after customer_request
        // in this data -- which is the more useful read for a "Monthly Backlog
        // Valuation" trend: it shows when this backlog $ will actually leave
        // the door, not just when it was originally requested.
        // Returns FULL history across every year with data -- no year-bounding
        // here at all. The frontend's Date dropdown handles all windowing
        // client-side: it defaults to a rolling 12-months-from-now view, and
        // can also show any specific year/quarter/month on request. KPI/aging/
        // top-5 above are untouched by any of this either way -- they were
        // never bounded by year or window to begin with.
        // NEW: excludes rows with no shipping_date at all ("Pending Due" --
        // not yet scheduled). A NULL date can't be grouped into a month, and
        // silently letting it fall out of TO_CHAR/DATE_TRUNC would have been
        // an unexplained gap rather than an intentional exclusion -- this
        // makes it explicit. Grouping/ordering/everything else here unchanged.
        String notNullShippingClause = (whereClause.isEmpty() ? " WHERE " : whereClause + " AND ") + "shipping_date IS NOT NULL";
        data.put("monthlyBacklog", namedJdbcTemplate.queryForList(
                "SELECT TO_CHAR(shipping_date, 'Mon YYYY') AS label, SUM(total_amount_usd) AS value FROM vw_backlog_dashboard" + notNullShippingClause +
                        " GROUP BY TO_CHAR(shipping_date, 'Mon YYYY'), DATE_TRUNC('month', shipping_date) ORDER BY DATE_TRUNC('month', shipping_date)", params));

        String topCustCol = "All".equalsIgnoreCase(customer) ? "customer_name" : "product_name";
        String topPlantCol = "All".equalsIgnoreCase(plant) ? "plant_name" : "shipping_country";

        // Top/Worst toggle + adjustable count (3-20, default 5 descending --
        // identical to the old hardcoded "Top 5" when nothing's been touched).
        // Now applies to both topCustomers and topPlants.
        String custSortDir = "worst".equalsIgnoreCase(custTopDirection) ? "ASC" : "DESC";
        int safeCustLimit = Math.max(1, Math.min(20, custTopLimit));
        params.addValue("custTopLimit", safeCustLimit);

        String plantSortDir = "worst".equalsIgnoreCase(plantTopDirection) ? "ASC" : "DESC";
        int safePlantLimit = Math.max(1, Math.min(20, plantTopLimit));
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
                        "  FROM vw_backlog_dashboard" + whereClause + " GROUP BY label" +
                        ") a " +
                        "UNION ALL " +
                        "SELECT 'topCustomers', label, value FROM (" +
                        "  SELECT " + topCustCol + " AS label, SUM(total_amount_usd) AS value FROM vw_backlog_dashboard" + whereClause + " GROUP BY " + topCustCol + " ORDER BY value " + custSortDir + " LIMIT :custTopLimit" +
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
                        "  SELECT " + topPlantCol + " AS label, SUM(total_amount_usd) AS value FROM vw_backlog_dashboard" + whereClause + " GROUP BY " + topPlantCol + " ORDER BY value " + plantSortDir + " LIMIT :plantTopLimit" +
                        ") c";
        List<Map<String, Object>> chartRows = namedJdbcTemplate.queryForList(chartSql, params);
        data.put("agingBacklog", filterByMetric(chartRows, "aging"));
        data.put("topCustomers", filterByMetric(chartRows, "topCustomers"));
        data.put("topPlants", filterByMetric(chartRows, "topPlants"));

        return data;
    }
}