package com.jagdish.sqlcopilot.service;

import org.springframework.ai.document.Document;
import org.springframework.ai.vectorstore.SearchRequest;
import org.springframework.ai.vectorstore.VectorStore;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

@Service
public class RagEngineService {

    private final VectorStore vectorStore;

    public RagEngineService(VectorStore vectorStore) {
        this.vectorStore = vectorStore;
    }


    public String findRelevantSkills(String userQuestion) {
        List<Document> similarDocs = vectorStore.similaritySearch(
                SearchRequest.builder()
                        .query(userQuestion)
                        .topK(10)
                        .build()
        );

        return similarDocs.stream()
                .map(Document::getText)
                .collect(Collectors.joining("\n"));
    }

    public void saveSkill(String skillName, String rules) {
        Document skillDoc = new Document(rules, Map.of("skill_name", skillName));
        vectorStore.add(List.of(skillDoc));
    }
}