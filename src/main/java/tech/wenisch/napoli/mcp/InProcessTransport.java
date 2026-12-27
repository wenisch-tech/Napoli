package tech.wenisch.napoli.mcp;

import io.modelcontextprotocol.common.McpTransportContext;
import io.modelcontextprotocol.server.McpStatelessServerHandler;
import io.modelcontextprotocol.spec.McpSchema;
import io.modelcontextprotocol.spec.McpStatelessServerTransport;
import reactor.core.publisher.Mono;

import java.util.UUID;

/** MCP messages passed by method call. Nothing listens on the network. */
final class InProcessTransport implements McpStatelessServerTransport {

    private McpStatelessServerHandler handler;

    @Override
    public void setMcpHandler(McpStatelessServerHandler handler) {
        this.handler = handler;
    }

    McpSchema.JSONRPCResponse send(McpTransportContext context, String method, Object params) {
        return handler.handleRequest(context,
                new McpSchema.JSONRPCRequest(method, UUID.randomUUID().toString(), params)).block();
    }

    @Override
    public Mono<Void> closeGracefully() {
        return Mono.empty();
    }
}
