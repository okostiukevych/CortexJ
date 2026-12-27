# Optional protocol adapters

Add `cortexj-mcp` or `cortexj-a2a` on JDK 17+. The shared
`cortexj-protocol-common` artifact provides internal framing and transport
checks. Runtime modules have no dependency on these adapters.

## MCP

The client targets the [2025-03-26 lifecycle](https://modelcontextprotocol.io/specification/2025-03-26/basic/lifecycle)
and [stdio and Streamable HTTP transports](https://modelcontextprotocol.io/specification/2025-03-26/basic/transports).
Call `initialize()` before discovery. The client checks the negotiated version,
sends the initialized notification and forwards the server's session id.
It supports paginated discovery, ToolDefinition conversion, text resources,
simple prompts and single-request JSON or SSE responses. SSE handling stops at
the matching response. Batch requests, resumable streams, client-side sampling
and persistent GET subscriptions are outside this profile.

```java
try (McpClient client = new McpClient(new HttpMcpTransport(endpoint))) {
    String server = client.initialize();
    List<ToolDefinition> definitions = client.toToolDefinitions();
}
```

Tool execution requires an explicit client opt-in. Review discovered schemas,
authorize each action and validate tool arguments in the handler. The embedded
server exposes only registered tools, text generators, resources and prompts.
Use `registerModel` for a text generator exposed as a tool accepting a prompt.
Handlers run inside the host process. Use only trusted child executables for
stdio. The child receives explicitly allowed environment keys and supplied
values. Avoid logging those values. Stdio calls are synchronous. Close the
transport to terminate a stalled child.

## A2A

This adapter implements the [A2A 0.1 task profile](https://a2a-protocol.org/v0.1.0/specification/)
requested in #268. It exposes `/.well-known/agent.json` and `/a2a` with
`tasks/send`, `tasks/sendSubscribe`, `tasks/get` and `tasks/cancel`.
Pass the service base URL to the client. The profile supports one text part,
lowercase task states and SSE status updates. Each request uses a fresh task
id. Duplicate ids are rejected while retained. Completed results cannot be
canceled. Handlers should observe interruption and `context.isCancelled()`.
The in-memory server admits eight active tasks, leaving capacity for status
queries and cancellation. It retains up to 256 tasks and evicts finished tasks first.
It does not provide persistence, multi-turn continuation, push notifications
or the newer message-based A2A API.

## Deployment boundaries

Clients check endpoints with HttpGuards, reject redirects and limit payloads
to 4 MiB by default. HTTP defaults to 30 seconds for the request and a separate
30-second body deadline. Private targets require deliberate configuration.
Use network egress controls for untrusted addresses. The embedded HTTP servers
bind to 127.0.0.1, check the Host header and reject browser Origin headers.
They have no authentication layer. Use only on a trusted local machine with
trusted local clients. Never expose them directly to an untrusted network.
