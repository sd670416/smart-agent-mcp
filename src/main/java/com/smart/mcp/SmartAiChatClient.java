package com.smart.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

@Component
final class SmartAiChatClient {
    private final RestClient client;
    private final ObjectMapper mapper;

    SmartAiChatClient(ObjectMapper mapper, @Value("${workbuddy.smart-ai.base-url}") String baseUrl) {
        this.mapper = mapper;
        var requests = new SimpleClientHttpRequestFactory();
        requests.setConnectTimeout(Duration.ofSeconds(5));
        requests.setReadTimeout(Duration.ofSeconds(30));
        this.client = RestClient.builder().baseUrl(baseUrl).requestFactory(requests).build();
    }

    Reply chat(UserCredential credential, String conversationId, String question, Selection selection,
            WorkBuddyTaskService.Cancellation cancellation) {
        cancellation.check();
        if (question == null || question.isBlank() || question.length() > 4000) {
            throw new IllegalArgumentException("Question must contain 1 to 4000 characters");
        }
        if (selection != null && (conversationId == null || conversationId.isBlank())) {
            throw new IllegalArgumentException("Confirmation requires an existing conversation");
        }
        String id = conversationId;
        if (id == null || id.isBlank()) {
            JsonNode created = post("/ai/external/workbuddy/conversations", credential)
                    .body(Map.of("title", "WorkBuddy")).retrieve().body(JsonNode.class);
            id = created == null ? "" : created.path("id").asText("");
            if (id.isBlank()) throw new IllegalStateException("Conversation creation returned no ID");
        }
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("conversationId", id);
        request.put("content", question);
        if (selection != null) request.put("clarification", selection);
        cancellation.check();
        ChatExchange.Result result = post("/ai/external/workbuddy/chat/stream", credential)
                .accept(MediaType.TEXT_EVENT_STREAM).body(request)
                .exchange((sent, response) -> {
                    if (!response.getStatusCode().is2xxSuccessful()) {
                        throw new IllegalStateException("Chat request returned HTTP " + response.getStatusCode().value());
                    }
                    MediaType type = response.getHeaders().getContentType();
                    if (type == null || !MediaType.TEXT_EVENT_STREAM.isCompatibleWith(type)) {
                        throw new IllegalStateException("Chat response is not an event stream");
                    }
                    var exchange = new ChatExchange();
                    cancellation.attach(response::close);
                    try (var reader = new BufferedReader(new InputStreamReader(response.getBody(), StandardCharsets.UTF_8))) {
                        var data = new StringBuilder();
                        for (String line; (line = reader.readLine()) != null;) {
                            cancellation.check();
                            if (line.isEmpty() && !data.isEmpty()) {
                                exchange.accept(mapper.readTree(data.toString()));
                                data.setLength(0);
                            } else if (line.startsWith("data:")) {
                                if (!data.isEmpty()) data.append('\n');
                                int start = line.startsWith("data: ") ? 6 : 5;
                                data.append(line.substring(start));
                                if (data.length() > 512_000) throw new IllegalStateException("Chat event exceeds the gateway limit");
                            }
                        }
                    } finally {
                        cancellation.detach();
                    }
                    return exchange.finish();
                });
        return new Reply(id, result);
    }

    void authorize(UserCredential credential) {
        client.get().uri("/ai/external/workbuddy/authorization")
                .headers(headers -> setCredentials(headers, credential)).retrieve().toBodilessEntity();
    }

    JsonNode authorizationIdentity(UserCredential credential) {
        return client.get().uri("/ai/external/workbuddy/authorization/identity")
                .headers(headers -> setCredentials(headers, credential)).retrieve().body(JsonNode.class);
    }

    private RestClient.RequestBodySpec post(String path, UserCredential credential) {
        return client.post().uri(path).contentType(MediaType.APPLICATION_JSON)
                .headers(headers -> setCredentials(headers, credential));
    }

    private void setCredentials(org.springframework.http.HttpHeaders headers, UserCredential credential) {
        headers.setBearerAuth(credential.token());
        headers.set("Tenant-Id", credential.tenantId());
        headers.set("Identity-Id", credential.identityId());
    }

    interface UserCredential {
        String token();
        String tenantId();
        String identityId();
    }

    record Selection(String clarificationId, String optionId) {}
    record Reply(String conversationId, ChatExchange.Result result) {}
}
