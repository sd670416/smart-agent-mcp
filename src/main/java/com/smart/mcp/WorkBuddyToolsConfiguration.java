package com.smart.mcp;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.transport.WebMvcStreamableServerTransportProvider;
import io.modelcontextprotocol.spec.McpSchema.CallToolResult;
import io.modelcontextprotocol.spec.McpSchema.JsonSchema;
import io.modelcontextprotocol.spec.McpSchema.Tool;
import java.util.List;
import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "workbuddy.business-enabled", havingValue = "true")
class WorkBuddyToolsConfiguration {
    private static final String CREDENTIAL = "workbuddy.user-credential";
    private static final Map<String, Object> STRING = Map.of("type", "string");

    @Bean
    org.springframework.boot.web.servlet.FilterRegistrationBean<org.springframework.web.filter.OncePerRequestFilter>
            workBuddyOAuthFilter(org.springframework.beans.factory.ObjectProvider<WorkBuddyOAuth> oauth) {
        org.springframework.web.filter.OncePerRequestFilter filter = new org.springframework.web.filter.OncePerRequestFilter() {
            @Override
            protected void doFilterInternal(jakarta.servlet.http.HttpServletRequest request,
                    jakarta.servlet.http.HttpServletResponse response, jakarta.servlet.FilterChain chain)
                    throws java.io.IOException, jakarta.servlet.ServletException {
                WorkBuddyOAuth gateway = oauth.getIfAvailable();
                if (gateway != null && gateway.credential(request.getHeader("Authorization")) == null) {
                    response.setStatus(401);
                    response.setHeader("WWW-Authenticate", gateway.challenge());
                    response.setHeader("Cache-Control", "no-store");
                    return;
                }
                chain.doFilter(request, response);
            }
        };
        var registration = new org.springframework.boot.web.servlet.FilterRegistrationBean<>(filter);
        registration.addUrlPatterns("/mcp");
        return registration;
    }

    @Bean
    WebMvcStreamableServerTransportProvider workBuddyTransport(ObjectMapper mapper,
            org.springframework.beans.factory.ObjectProvider<WorkBuddyOAuth> oauth) {
        return WebMvcStreamableServerTransportProvider.builder()
                .jsonMapper(new JacksonMcpJsonMapper(mapper))
                .mcpEndpoint("/mcp")
                .contextExtractor(request -> {
                    String authorization = request.headers().firstHeader("Authorization");
                    WorkBuddyOAuth gateway = oauth.getIfAvailable();
                    if (gateway != null) {
                        Credential credential = gateway.credential(authorization);
                        return credential == null ? McpTransportContext.EMPTY
                                : McpTransportContext.create(Map.of(CREDENTIAL, credential));
                    }
                    String tenant = request.headers().firstHeader("Tenant-Id");
                    String identity = request.headers().firstHeader("Identity-Id");
                    if (authorization == null || !authorization.startsWith("Bearer ")
                            || authorization.substring(7).isBlank() || tenant == null || tenant.isBlank()
                            || identity == null || identity.isBlank()) {
                        return McpTransportContext.EMPTY;
                    }
                    return McpTransportContext.create(Map.of(CREDENTIAL,
                            new Credential(authorization.substring(7), tenant, identity)));
                }).build();
    }

    @Bean
    List<SyncToolSpecification> workBuddyBusinessTools(SmartAiChatClient client, WorkBuddyTaskService tasks, ObjectMapper mapper) {
        Tool chat = tool("engineering_agent_chat",
                "Ask the engineering assistant. Reuse the returned conversationId for follow-up questions.",
                Map.of("question", STRING, "conversationId", STRING, "requestId", STRING), List.of("question", "requestId"));
        Tool confirm = tool("engineering_agent_confirm",
                "Submit an option explicitly selected by the user from the assistant's clarification.",
                Map.of("conversationId", STRING, "clarificationId", STRING, "optionId", STRING, "requestId", STRING),
                List.of("conversationId", "clarificationId", "optionId", "requestId"));
        Tool status = tool("engineering_agent_status", "Get the status and result of an existing WorkBuddy task.",
                Map.of("taskId", STRING), List.of("taskId"));
        Tool cancel = tool("engineering_agent_cancel", "Request cancellation of an existing WorkBuddy task.",
                Map.of("taskId", STRING), List.of("taskId"));
        return List.of(
                SyncToolSpecification.builder().tool(chat).callHandler((exchange, request) ->
                        execute(exchange.transportContext(), mapper, credential -> submit(client, tasks, credential,
                                request.arguments(), required(request.arguments(), "question"), null))).build(),
                SyncToolSpecification.builder().tool(confirm).callHandler((exchange, request) ->
                        execute(exchange.transportContext(), mapper, credential -> submit(client, tasks, credential,
                                request.arguments(), "Confirm selected option",
                                new SmartAiChatClient.Selection(required(request.arguments(), "clarificationId"),
                                        required(request.arguments(), "optionId"))))).build(),
                SyncToolSpecification.builder().tool(status).callHandler((exchange, request) ->
                        execute(exchange.transportContext(), mapper, credential -> {
                            client.authorize(credential);
                            return tasks.status(credential, required(request.arguments(), "taskId"));
                        })).build(),
                SyncToolSpecification.builder().tool(cancel).callHandler((exchange, request) ->
                        execute(exchange.transportContext(), mapper, credential -> {
                            client.authorize(credential);
                            return tasks.cancel(credential, required(request.arguments(), "taskId"));
                        })).build());
    }

    private WorkBuddyTaskService.Snapshot submit(SmartAiChatClient client, WorkBuddyTaskService tasks,
            Credential credential, Map<String, Object> arguments, String question, SmartAiChatClient.Selection selection) {
        String conversationId = selection == null ? string(arguments, "conversationId") : required(arguments, "conversationId");
        String normalizedId = conversationId == null || conversationId.isBlank() ? null : conversationId.trim();
        String requestId = required(arguments, "requestId");
        client.authorize(credential);
        return tasks.submit(credential, requestId, new WorkBuddyTaskService.Request(normalizedId, question, selection),
                cancellation -> client.chat(credential, normalizedId, question, selection, cancellation));
    }

    private Tool tool(String name, String description, Map<String, Object> properties, List<String> required) {
        return Tool.builder().name(name).description(description)
                .inputSchema(new JsonSchema("object", properties, required, false, null, null)).build();
    }

    private CallToolResult execute(McpTransportContext context, ObjectMapper mapper,
            java.util.function.Function<Credential, WorkBuddyTaskService.Snapshot> action) {
        if (!(context.get(CREDENTIAL) instanceof Credential credential)) {
            return error("User authorization is required.");
        }
        try {
            var reply = action.apply(credential);
            var result = mapper.valueToTree(reply);
            return CallToolResult.builder().structuredContent(result).addTextContent(result.toString()).build();
        } catch (IllegalArgumentException invalidRequest) {
            return error(invalidRequest.getMessage());
        } catch (java.util.concurrent.RejectedExecutionException busy) {
            return error("The gateway or conversation is busy. Retry with the same request ID.");
        } catch (Exception upstreamFailure) {
            return error("The engineering assistant request could not be completed.");
        }
    }

    private String required(Map<String, Object> arguments, String key) {
        String value = string(arguments, key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return value;
    }

    private String string(Map<String, Object> arguments, String key) {
        Object value = arguments == null ? null : arguments.get(key);
        if (value == null || value instanceof String) return (String) value;
        throw new IllegalArgumentException("Invalid " + key);
    }

    private CallToolResult error(String message) {
        return CallToolResult.builder().isError(true).addTextContent(message).build();
    }

    record Credential(String token, String tenantId, String identityId)
            implements SmartAiChatClient.UserCredential {
        @Override public String toString() { return "WorkBuddy credential"; }
    }
}
