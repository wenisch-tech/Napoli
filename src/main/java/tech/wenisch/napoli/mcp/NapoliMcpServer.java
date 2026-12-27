package tech.wenisch.napoli.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.json.jackson3.JacksonMcpJsonMapper;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.spec.McpSchema;
import jakarta.annotation.PreDestroy;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * Napoli's MCP server, and the only door the assistant has. A call carries the {@link ToolScope} of the
 * person it is made for.
 */
@Component
public class NapoliMcpServer {

    private static final String SCOPE = "napoli.scope";

    /** What a tool answered. */
    public record Answer(String text, boolean failed) {
    }

    private final InProcessTransport transport = new InProcessTransport();
    private final McpStatelessSyncServer server;

    public NapoliMcpServer() {
        this.server = McpServer.sync(transport)
                .serverInfo("napoli", "1")
                .jsonMapper(new JacksonMcpJsonMapper(JsonMapper.builder().build()))
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .immediateExecution(true)
                .tools(ClusterTools.all(context -> (ToolScope) context.get(SCOPE)))
                .build();
    }

    public List<McpSchema.Tool> tools() {
        McpSchema.JSONRPCResponse response = transport.send(McpTransportContext.EMPTY, "tools/list", Map.of());
        return ((McpSchema.ListToolsResult) response.result()).tools();
    }

    public Answer call(ToolScope scope, String tool, Map<String, Object> arguments) {
        McpSchema.JSONRPCResponse response = transport.send(McpTransportContext.create(Map.of(SCOPE, scope)),
                "tools/call", Map.of("name", tool, "arguments", arguments));
        if (response.error() != null) {
            return new Answer(response.error().message(), true);
        }
        McpSchema.CallToolResult result = (McpSchema.CallToolResult) response.result();
        String text = result.content().stream()
                .filter(McpSchema.TextContent.class::isInstance)
                .map(c -> ((McpSchema.TextContent) c).text())
                .collect(Collectors.joining("\n"));
        return new Answer(text, Boolean.TRUE.equals(result.isError()));
    }

    @PreDestroy
    void close() {
        server.close();
    }
}
