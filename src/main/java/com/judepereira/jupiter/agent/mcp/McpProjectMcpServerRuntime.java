package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.agent.llm.dto.ToolDefinition;
import com.judepereira.jupiter.agent.tools.ToolExecutionContext;
import com.judepereira.jupiter.agent.tools.ToolExecutionResult;
import com.judepereira.jupiter.persistence.Persistence;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.mcp.client.McpClient;
import dev.langchain4j.mcp.client.McpClientListener;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import lombok.extern.log4j.Log4j2;

@Log4j2

final class McpProjectMcpServerRuntime implements AutoCloseable {
    private static final DiscoveryState NO_TOOLS = new DiscoveryState(Map.of(), List.of(), Map.of());

    private volatile Persistence.McpServerView server;
    private volatile Connection connection = new Connection(false);

    private static final class Connection {
        final boolean oauth;
        final AtomicReference<RuntimeState> state = new AtomicReference<>(
                new RuntimeState(NO_TOOLS, McpRuntimeEvents.ConnectionStatus.CONNECTING, "connecting", false));
        McpClient client;

        Connection(boolean oauth) {
            this.oauth = oauth;
        }
    }

    private record RuntimeState(DiscoveryState tools, McpRuntimeEvents.ConnectionStatus status, String message,
            boolean oauthFailed) {
    }

    private record DiscoveryState(Map<String, McpToolAdapter> rawExecutors, List<ToolDefinition> definitions,
            Map<String, McpProjectToolExecutor> executors) {
    }
    private Map<String, String> projectEnvironmentVariables;
    private final McpTemplateResolver templateResolver;
    private final McpClientFactory clientFactory;
    private final McpRuntimeListener runtimeListener;

    private McpProjectMcpServerRuntime(Persistence.McpServerView server,
            Map<String, String> projectEnvironmentVariables, McpTemplateResolver templateResolver,
            McpClientFactory clientFactory, McpRuntimeListener runtimeListener) {
        this.server = server;
        this.projectEnvironmentVariables = projectEnvironmentVariables;
        this.templateResolver = templateResolver;
        this.clientFactory = clientFactory;
        this.runtimeListener = runtimeListener;
    }

    static McpProjectMcpServerRuntime connect(Persistence.McpServerView server,
            Map<String, String> projectEnvironmentVariables, McpTemplateResolver templateResolver,
            McpClientFactory clientFactory, McpRuntimeListener runtimeListener) {
        McpProjectMcpServerRuntime runtime = new McpProjectMcpServerRuntime(server, projectEnvironmentVariables,
                templateResolver, clientFactory, runtimeListener);
        runtime.reconnect();
        return runtime;
    }

    synchronized void updateConfiguration(Persistence.McpServerView server,
            Map<String, String> projectEnvironmentVariables) {
        this.server = server;
        this.projectEnvironmentVariables = projectEnvironmentVariables;
    }

    synchronized void reconnect() {
        Connection previous = connection;
        Connection current = new Connection(server.oauth() != null);
        connection = current;
        if (!current.oauth && !previous.oauth) {
            current.state.set(new RuntimeState(onlyDiscovered(previous.state.get().tools()),
                    McpRuntimeEvents.ConnectionStatus.CONNECTING, "connecting", false));
        }
        closeClient(previous);
        publishStatus(current);
        try {
            Map<String, String> resolvedHeaders = templateResolver.resolveHeaders(server.headers(),
                    projectEnvironmentVariables);
            Listener listener = new Listener(current);
            if (current.oauth) {
                current.client = clientFactory.createOAuth(server, resolvedHeaders, listener,
                        failure -> onOAuthFailure(current, failure));
            } else {
                String resolvedUrl = templateResolver.resolve("MCP server URL", server.url(),
                        projectEnvironmentVariables);
                current.client = clientFactory.create(server.name(), resolvedUrl, resolvedHeaders, listener);
            }
            if (!refreshTools(current) && current.state.get().oauthFailed()) {
                closeClient(current);
            }
        } catch (McpToolCollisionException e) {
            closeClient(current);
            throw e;
        } catch (Exception e) {
            connectionFailed(current, e);
            closeClient(current);
        }
    }

    private synchronized boolean refreshTools(Connection current) {
        if (connection != current || current.client == null || current.state.get().oauthFailed()) {
            return false;
        }
        try {
            return discoverTools(current);
        } catch (Exception e) {
            connectionFailed(current, e);
            if (e instanceof McpToolCollisionException collision) {
                throw collision;
            }
            return false;
        }
    }

    private boolean discoverTools(Connection current) {
        McpClient currentClient = current.client;
        List<ToolSpecification> remoteTools = currentClient.listTools();
        Map<String, McpProjectToolExecutor> nextExecutors = new LinkedHashMap<>();
        Map<String, McpToolAdapter> nextDiscoveredExecutors = new LinkedHashMap<>();
        List<ToolDefinition> nextDefinitions = new ArrayList<>(remoteTools.size());
        for (ToolSpecification specification : remoteTools) {
            McpToolAdapter adapter = McpToolAdapter.from(currentClient, templateResolver.slugify(server.name()),
                    specification);
            nextDiscoveredExecutors.put(specification.name(), adapter);
            if (nextExecutors.putIfAbsent(adapter.modelToolName(), adapter) != null) {
                throw new McpToolCollisionException("MCP tool name collision: " + adapter.modelToolName());
            }
            nextDefinitions.add(adapter.definition());
        }
        Map<String, McpProjectToolExecutor> disabledFilteredExecutors = new LinkedHashMap<>(nextExecutors);
        disabledFilteredExecutors.entrySet().removeIf(
                entry -> server.disabledToolNames().contains(((McpToolAdapter) entry.getValue()).remoteToolName()));
        List<ToolDefinition> enabledDefinitions = nextDefinitions.stream()
                .filter(definition -> disabledFilteredExecutors.containsKey(definition.getName())).toList();
        DiscoveryState tools = new DiscoveryState(Map.copyOf(nextDiscoveredExecutors), enabledDefinitions,
                Map.copyOf(disabledFilteredExecutors));
        RuntimeState previous = current.state.getAndUpdate(state -> state.oauthFailed()
                ? state
                : new RuntimeState(tools, McpRuntimeEvents.ConnectionStatus.READY, "ready", false));
        if (!current.state.get().oauthFailed()) {
            if (previous.status() != McpRuntimeEvents.ConnectionStatus.READY) {
                publishStatus(current);
            }
            runtimeListener.onToolsChanged(server.id());
        }
        return !current.state.get().oauthFailed();
    }

    long serverId() {
        return server.id();
    }

    String serverName() {
        return server.name();
    }

    Persistence.McpServerView serverView() {
        return server;
    }

    McpRuntimeEvents.ConnectionStatus status() {
        return connection.state.get().status();
    }

    String statusMessage() {
        return connection.state.get().message();
    }

    McpProjectToolSnapshot snapshot(long projectId) {
        DiscoveryState current = connection.state.get().tools();
        return new McpProjectToolSnapshot(projectId, current.definitions(), guardedExecutors(current));
    }

    private Map<String, McpProjectToolExecutor> guardedExecutors(DiscoveryState state) {
        Map<String, McpProjectToolExecutor> currentExecutors = state.executors();
        Map<String, McpProjectToolExecutor> guarded = new LinkedHashMap<>();
        currentExecutors.forEach((name, delegate) -> guarded.put(name, new McpProjectToolExecutor() {
            @Override
            public String modelToolName() {
                return delegate.modelToolName();
            }

            @Override
            public String serverSlug() {
                return delegate.serverSlug();
            }

            @Override
            public String toolSlug() {
                return delegate.toolSlug();
            }

            @Override
            public ToolExecutionResult execute(Map<String, Object> args, ToolExecutionContext context)
                    throws Exception {
                String rawName = ((McpToolAdapter) delegate).remoteToolName();
                Connection current = connection;
                RuntimeState state = current.state.get();
                McpProjectToolExecutor currentExecutor = state.tools().executors().get(name);
                if (state.oauthFailed()) {
                    throw new IllegalStateException(state.message());
                }
                if (state.status() != McpRuntimeEvents.ConnectionStatus.READY || currentExecutor == null
                        || !((McpToolAdapter) currentExecutor).remoteToolName().equals(rawName)
                        || server.disabledToolNames().contains(rawName)) {
                    throw new IllegalStateException("MCP tool is unavailable: " + rawName);
                }
                try {
                    return currentExecutor.execute(args, context);
                } catch (Exception e) {
                    RuntimeState failed = current.state.get();
                    if (failed.oauthFailed()) {
                        throw new IllegalStateException(failed.message(), e);
                    }
                    throw e;
                }
            }
        }));
        return Map.copyOf(guarded);
    }

    List<DiscoveredTool> discoveredTools() {
        List<DiscoveredTool> result = new ArrayList<>();
        DiscoveryState current = connection.state.get().tools();
        for (McpToolAdapter adapter : current.rawExecutors().values()) {
            result.add(new DiscoveredTool(adapter.remoteToolName(), adapter.definition().getDescription(),
                    server.disabledToolNames().contains(adapter.remoteToolName())));
        }
        return List.copyOf(result);
    }

    record DiscoveredTool(String name, String description, boolean disabled) {
    }

    @Override
    public synchronized void close() {
        Connection previous = connection;
        Connection closed = new Connection(false);
        closed.state.set(new RuntimeState(NO_TOOLS, McpRuntimeEvents.ConnectionStatus.CLOSED, "closed", false));
        connection = closed;
        closeClient(previous);
        publishStatus(closed);
    }

    private void closeClient(Connection current) {
        McpClient currentClient = current.client;
        current.client = null;
        if (currentClient != null) {
            try {
                currentClient.close();
            } catch (Exception e) {
                log.warn("Failed to close MCP client for server {} ({})", server.id(), e.getClass().getSimpleName());
            }
        }
    }

    private void connectionFailed(Connection current, Exception e) {
        RuntimeState previous = current.state.getAndUpdate(state -> {
            if (state.oauthFailed()) {
                return state;
            }
            return new RuntimeState(onlyDiscovered(state.tools()), McpRuntimeEvents.ConnectionStatus.FAILED,
                    e.getClass().getSimpleName(), false);
        });
        if (!previous.oauthFailed()) {
            publishStatus(current);
        }
    }

    private static DiscoveryState onlyDiscovered(DiscoveryState tools) {
        return new DiscoveryState(tools.rawExecutors(), List.of(), Map.of());
    }

    private void onOAuthFailure(Connection current, McpClientFactory.OAuthFailure failure) {
        var status = failure.authorizationRequired()
                ? McpRuntimeEvents.ConnectionStatus.AUTHORIZATION_REQUIRED
                : McpRuntimeEvents.ConnectionStatus.FAILED;
        current.state.set(new RuntimeState(NO_TOOLS, status, failure.message(), true));
        // The HTTP publisher may be completing an operation that reload/close is
        // waiting on.
        Thread.startVirtualThread(() -> {
            if (connection == current) {
                publishStatus(current);
                runtimeListener.onToolsChanged(server.id());
            }
        });
    }

    private void publishStatus(Connection current) {
        RuntimeState state = current.state.get();
        runtimeListener.onStatusChanged(server.id(), server.name(), state.status(), state.message());
    }

    private final class Listener implements McpClientListener {
        private final Connection current;

        private Listener(Connection current) {
            this.current = current;
        }

        @Override
        public void onNotificationToolsListChanged() {
            if (current.oauth) {
                Thread.startVirtualThread(() -> refreshTools(current));
            } else {
                refreshTools(current);
            }
        }
    }

    interface McpRuntimeListener {
        void onStatusChanged(long serverId, String serverName, McpRuntimeEvents.ConnectionStatus status,
                String message);

        void onToolsChanged(long serverId);
    }
}
