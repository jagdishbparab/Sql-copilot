package com.jagdish.sqlcopilot.controller;

import com.jagdish.sqlcopilot.service.DashboardService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/dashboard")
@CrossOrigin(origins = "*")
public class DashboardController {

    private final DashboardService dashboardService;

    public DashboardController(DashboardService dashboardService) {
        this.dashboardService = dashboardService;
    }

    @GetMapping("/inventory/filters")
    public ResponseEntity<Map<String, Object>> getInventoryFilters(
            @RequestParam(name = "region", defaultValue = "All") String region,
            @RequestParam(name = "plantCountry", defaultValue = "All") String plantCountry,
            @RequestParam(name = "plant", defaultValue = "All") String plant,
            @RequestParam(name = "materialType", defaultValue = "All") String materialType,
            @RequestParam(name = "materialName", defaultValue = "All") String materialName) {
        return ResponseEntity.ok(dashboardService.getInventoryFilters(region, plantCountry, plant, materialType, materialName));
    }

    @GetMapping("/backlog/filters")
    public ResponseEntity<Map<String, Object>> getBacklogFilters(
            @RequestParam(name = "shippingRegion", defaultValue = "All") String shippingRegion,
            @RequestParam(name = "plant", defaultValue = "All") String plant,
            @RequestParam(name = "customer", defaultValue = "All") String customer,
            @RequestParam(name = "product", defaultValue = "All") String product,
            @RequestParam(name = "shippingCountry", defaultValue = "All") String shippingCountry) {
        return ResponseEntity.ok(dashboardService.getBacklogFilters(shippingRegion, plant, customer, product, shippingCountry));
    }

    @GetMapping("/inventory")
    public ResponseEntity<Map<String, List<Map<String, Object>>>> getInventoryDashboard(
            @RequestParam(name = "region", defaultValue = "All") String region,
            @RequestParam(name = "plantCountry", defaultValue = "All") String plantCountry,
            @RequestParam(name = "plant", defaultValue = "All") String plant,
            @RequestParam(name = "materialType", defaultValue = "All") String materialType,
            @RequestParam(name = "materialName", defaultValue = "All") String materialName,
            @RequestParam(name = "topDirection", defaultValue = "top") String topDirection,
            @RequestParam(name = "topLimit", defaultValue = "5") int topLimit,
            @RequestParam(name = "dateType", required = false) String dateType,
            @RequestParam(name = "dateYear", required = false) String dateYear,
            @RequestParam(name = "dateQuarter", required = false) String dateQuarter,
            @RequestParam(name = "dateMonth", required = false) String dateMonth) {
        return ResponseEntity.ok(dashboardService.getInventoryData(region, plantCountry, plant, materialType, materialName, topDirection, topLimit, dateType, dateYear, dateQuarter, dateMonth));
    }

    @GetMapping("/backlog")
    public ResponseEntity<Map<String, List<Map<String, Object>>>> getBacklogDashboard(
            @RequestParam(name = "shippingRegion", defaultValue = "All") String shippingRegion,
            @RequestParam(name = "plant", defaultValue = "All") String plant,
            @RequestParam(name = "customer", defaultValue = "All") String customer,
            @RequestParam(name = "product", defaultValue = "All") String product,
            @RequestParam(name = "shippingCountry", defaultValue = "All") String shippingCountry,
            @RequestParam(name = "custTopDirection", defaultValue = "top") String custTopDirection,
            @RequestParam(name = "custTopLimit", defaultValue = "5") int custTopLimit,
            @RequestParam(name = "plantTopDirection", defaultValue = "top") String plantTopDirection,
            @RequestParam(name = "plantTopLimit", defaultValue = "5") int plantTopLimit,
            @RequestParam(name = "dateType", required = false) String dateType,
            @RequestParam(name = "dateYear", required = false) String dateYear,
            @RequestParam(name = "dateQuarter", required = false) String dateQuarter,
            @RequestParam(name = "dateMonth", required = false) String dateMonth) {
        return ResponseEntity.ok(dashboardService.getBacklogData(shippingRegion, plant, customer, product, shippingCountry, custTopDirection, custTopLimit, plantTopDirection, plantTopLimit, dateType, dateYear, dateQuarter, dateMonth));
    }
}