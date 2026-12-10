package com.smart.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/** Collects public chat events for a single upstream request. */
final class ChatExchange {
    private static final Set<String> TERMINAL = Set.of(
            "COMPLETED", "FAILED", "CANCELLED", "TIMEOUT", "PERMISSION_DENIED");

    private final StringBuilder answer = new StringBuilder();
    private String runId;
    private String traceId;
    private String status;
    private String errorCode;
    private JsonNode clarification;
    private final List<Dataset> datasets = new ArrayList<>();
    private long datasetCharacters;

    void accept(JsonNode event) {
        if (!event.isObject()) throw new IllegalArgumentException("Invalid chat event");
        runId = event.path("runId").asText(runId);
        traceId = event.path("traceId").asText(traceId);
        String code = event.path("code").asText("");
        switch (event.path("type").asText()) {
            case "message_delta" -> {
                String chunk = event.path("text").asText("");
                if ((long) answer.length() + chunk.length() > 128_000) {
                    throw new IllegalStateException("Chat response exceeds the gateway limit");
                }
                answer.append(chunk);
            }
            case "clarification" -> clarification = event.path("data");
            case "business_dataset" -> {
                JsonNode data = event.path("data");
                datasetCharacters += data.toString().length();
                if (!data.isObject() || datasetCharacters > 512_000) {
                    throw new IllegalStateException("Structured results exceed the gateway limit");
                }
                datasets.add(new Dataset(event.path("toolKey").asText(), data));
            }
            case "message_end" -> {
                if (status == null) status = "COMPLETED";
            }
            case "status" -> {
                if (TERMINAL.contains(code)) status = code;
            }
            case "error" -> {
                errorCode = code;
                if (status == null || "COMPLETED".equals(status)) status = "FAILED";
            }
            default -> { }
        }
    }

    Result finish() {
        if (status == null) {
            return new Result("STREAM_INTERRUPTED", runId, traceId, "", null, null, List.of());
        }
        if ("COMPLETED".equals(status) && clarification != null) {
            return new Result("WAITING_CONFIRMATION", runId, traceId, answer.toString(), clarification, null, List.of());
        }
        return new Result(status, runId, traceId,
                "COMPLETED".equals(status) ? answer.toString() : "", null, errorCode,
                "COMPLETED".equals(status) ? List.copyOf(datasets) : List.of());
    }

    record Result(String status, String runId, String traceId, String answer,
                  JsonNode clarification, String errorCode, List<Dataset> datasets) {}

    record Dataset(String tool, JsonNode data) {}
}
