package com.smart.mcp;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;

@SpringBootApplication
public class SmartAgentMcpApplication {
    public static void main(String[] args) {
        SpringApplication.run(SmartAgentMcpApplication.class, args);
    }

    @Bean
    ToolCallbackProvider gatewayTools(@Value("${workbuddy.business-enabled:false}") boolean enabled) {
        return MethodToolCallbackProvider.builder().toolObjects(new GatewayTools(enabled)).build();
    }

    public static final class GatewayTools {
        private final boolean enabled;

        GatewayTools(boolean enabled) {
            this.enabled = enabled;
        }

        @Tool(name = "engineering_agent_capabilities",
                description = "Check the engineering MCP gateway connection and available integration features.")
        public GatewayCapabilities capabilities() {
            return new GatewayCapabilities("smart-agent-mcp", "streamable-http", enabled);
        }
    }

    public record GatewayCapabilities(String service, String transport, boolean businessQueriesEnabled) {}
}
