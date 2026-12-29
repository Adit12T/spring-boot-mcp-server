package com.example.mcp.config;

import io.modelcontextprotocol.spec.McpError;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.module.SimpleModule;

/**
 * Answers a bad MCP request with a plain JSON-RPC error. The MCP library (Java SDK 2.2.1) puts the exception object
 * itself in the response body, so without this the caller gets the full stack trace: class names, library versions
 * and line numbers.
 */
@Configuration
public class McpErrorConfig {

    @Bean
    JacksonModule mcpErrorModule() {
        return new SimpleModule("mcp-error").addSerializer(McpError.class, new McpErrorSerializer());
    }

    static final class McpErrorSerializer extends ValueSerializer<McpError> {

        private static final int INTERNAL_ERROR = -32603;

        @Override
        public void serialize(McpError e, JsonGenerator json, SerializationContext context) {
            var error = e.getJsonRpcError();
            json.writeStartObject();
            json.writeStringProperty("jsonrpc", "2.0");
            json.writeNullProperty("id");
            json.writeObjectPropertyStart("error");
            json.writeNumberProperty("code", error == null ? INTERNAL_ERROR : error.code());
            json.writeStringProperty("message", error == null ? "Internal error" : error.message());
            json.writeEndObject();
            json.writeEndObject();
        }
    }
}
