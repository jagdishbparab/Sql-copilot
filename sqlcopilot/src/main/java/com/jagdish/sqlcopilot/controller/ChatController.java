package com.jagdish.sqlcopilot.controller;

import com.jagdish.sqlcopilot.dto.ChatResponse;
import com.jagdish.sqlcopilot.service.OrchestratorService;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

@RestController
@CrossOrigin(origins = "*")
public class ChatController {

    private final OrchestratorService orchestratorService;

    public ChatController(OrchestratorService orchestratorService) {
        this.orchestratorService = orchestratorService;
    }

    // http://localhost:8080/api/chat
    // Replace the existing chat method in ChatController.java with this:
    @PostMapping("/api/chat")
    public ResponseEntity<ChatResponse> chat(@RequestBody Map<String, String> request) {
        String question = request.get("question");
        // Defaults to "qwen" if the frontend forgets to send it
        String model = request.getOrDefault("model", "qwen");
        ChatResponse response = orchestratorService.processUserQuery(question, model);
        return ResponseEntity.ok(response);
    }
    // http://localhost:8080/skill
    @PostMapping("/skill")
    public String addSkill(@RequestBody Map<String, String> request) {
        orchestratorService.saveNewSkill(request.get("name"), request.get("rules"));
        return "Skill successfully saved to PGVector Store!";
    }
}