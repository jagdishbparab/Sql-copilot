package com.jagdish.sqlcopilot.dto;

public class ChatResponse {
    private String summary;
    private String rawData;
    private String generatedSql;
    private String chartType; // NEW FIELD: "BAR", "LINE", "PIE", or "NONE"

    public ChatResponse(String summary, String rawData, String generatedSql, String chartType) {
        this.summary = summary;
        this.rawData = rawData;
        this.generatedSql = generatedSql;
        this.chartType = chartType;
    }

    public String getSummary() {
        return summary;
    }

    public String getRawData() {
        return rawData;
    }

    public String getGeneratedSql() {
        return generatedSql;
    }

    public String getChartType() {
        return chartType;
    }
}