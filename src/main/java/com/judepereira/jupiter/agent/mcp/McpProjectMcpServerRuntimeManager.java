package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.agent.llm.dto.ToolDefinition;
import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import com.judepereira.jupiter.security.RuntimeEnvironment;
import jakarta.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import lombok.extern.log4j.Log4j2;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Log4j2
@Service
public class McpProjectMcpServerRuntimeManager implements McpProjectMcpServerRuntime.McpRuntimeListener {
    private final AppStateService appStateService;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final McpClientFactory clientFactory;
    private final McpTemplateResolver templateResolver;

    public McpProjectMcpServerRuntimeManager(AppStateService appStateService,
            ApplicationEventPublisher applicationEventPublisher, McpClientFactory clientFactory,
            RuntimeEnvironment runtimeEnvironment) {
        this.appStateService = appStateService;
        this.applicationEventPublisher = applicationEventPublisher;
        this.clientFactory = clientFactory;
        this.templateResolver = new McpTemplateResolver(System::getenv, runtimeEnvironment::get);
    }
    private final Map<Long, ProjectRuntime> runtimes = new ConcurrentHashMap<>();
    private final Map<Long, Object> projectLocks = new ConcurrentHashMap<>();
    private final Map<Long, String> projectToolFingerprints = new ConcurrentHashMap<>();

    public void reloadProject(long projectId) {
        synchronized (projectLocks.computeIfAbsent(projectId, ignored -> new Object())) {
            List<McpServerView> servers = appStateService.loadEnabledMcpServersForProject(projectId);
            ProjectRuntime runtime = runtimes.computeIfAbsent(projectId, ProjectRuntime::new);
            runtime.reload(servers);
            applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpRuntimeChanged(projectId));
            String fingerprint = runtime.toolFingerprint();
            String previousFingerprint = projectToolFingerprints.put(projectId, fingerprint);
            if (previousFingerprint != null && !previousFingerprint.equals(fingerprint)) {
                applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpToolsChanged(projectId));
            }
        }
    }

    public void reloadVisibleProjects() {
        for (var project : appStateService.loadViewData().projects()) {
            if (project == null) {
                continue;
            }
            reloadProject(project.id());
        }
    }

    public void initializeVisibleProjects() {
        reloadVisibleProjects();
    }

    public McpProjectToolSnapshot snapshot(long projectId) {
        synchronized (projectLocks.computeIfAbsent(projectId, ignored -> new Object())) {
            ProjectRuntime runtime = runtimes.get(projectId);
            List<McpServerView> enabledServers = appStateService.loadEnabledMcpServersForProject(projectId);
            if (runtime == null || enabledServers.isEmpty()) {
                return new McpProjectToolSnapshot(projectId, List.of(), Map.of());
            }
            Set<Long> allowedServerIds = enabledServers.stream().map(McpServerView::id).collect(Collectors.toSet());
            return runtime.snapshot(allowedServerIds);
        }
    }

    public record DiscoveredServer(long serverId, String serverName, McpRuntimeEvents.ConnectionStatus status,
            List<DiscoveredTool> tools) {
    }

    public record DiscoveredTool(String name, String description, boolean disabled) {
    }

    public List<DiscoveredServer> discoveredServers() {
        Map<Long, List<DiscoveredServer>> byServer = new TreeMap<>();
        for (ProjectRuntime runtime : runtimes.values()) {
            for (var server : runtime.discoveredServers()) {
                byServer.computeIfAbsent(server.serverId(), ignored -> new ArrayList<>()).add(server);
            }
        }
        return byServer.values().stream().map(instances -> {
            DiscoveredServer representative = instances.stream()
                    .max(Comparator.comparingInt(server -> statusRank(server.status()))).orElseThrow();
            Map<String, DiscoveredTool> tools = new TreeMap<>();
            for (DiscoveredServer instance : instances) {
                for (DiscoveredTool tool : instance.tools()) {
                    tools.merge(tool.name(), tool,
                            (left, right) -> new DiscoveredTool(left.name(),
                                    left.description() != null ? left.description() : right.description(),
                                    left.disabled() && right.disabled()));
                }
            }
            return new DiscoveredServer(representative.serverId(), representative.serverName(), representative.status(),
                    List.copyOf(tools.values()));
        }).toList();
    }

    private static int statusRank(McpRuntimeEvents.ConnectionStatus status) {
        return switch (status) {
            case READY -> 3;
            case CONNECTING -> 2;
            case FAILED -> 1;
            case CLOSED -> 0;
        };
    }

    public Map<Long, McpRuntimeEvents.ConnectionStatus> connectionStatuses(long projectId) {
        ProjectRuntime runtime = runtimes.get(projectId);
        if (runtime == null) {
            return Map.of();
        }
        return runtime.connectionStatuses();
    }

    public void closeProject(long projectId) {
        synchronized (projectLocks.computeIfAbsent(projectId, ignored -> new Object())) {
            ProjectRuntime runtime = runtimes.remove(projectId);
            projectToolFingerprints.remove(projectId);
            if (runtime != null) {
                runtime.close();
            }
        }
    }

    @PreDestroy
    public void close() {
        Throwable failure = null;
        for (Long projectId : List.copyOf(runtimes.keySet())) {
            try {
                closeProject(projectId);
            } catch (RuntimeException | Error closeFailure) {
                if (failure == null) {
                    failure = closeFailure;
                } else {
                    failure.addSuppressed(closeFailure);
                }
            }
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure instanceof RuntimeException exception) {
            throw exception;
        }
    }

    @Override
    public void onStatusChanged(long projectId, long serverId, McpRuntimeEvents.ConnectionStatus status,
            String message) {
        ProjectRuntime runtime = runtimes.get(projectId);
        if (runtime == null || !runtime.containsServer(serverId)) {
            return;
        }
        applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpServerStatusChanged(projectId, serverId,
                runtime.serverName(serverId), status, message));
    }

    @Override
    public void onToolsChanged(long projectId, long serverId) {
        ProjectRuntime runtime = runtimes.get(projectId);
        if (runtime != null && runtime.containsServer(serverId)) {
            applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpToolsChanged(projectId));
        }
    }

    @Override
    public boolean isToolAvailable(long projectId, long serverId, String toolName) {
        return appStateService.loadEnabledMcpServersForProject(projectId).stream()
                .filter(server -> server.id() == serverId)
                .anyMatch(server -> !server.disabledToolNames().contains(toolName));
    }

    private final class ProjectRuntime {
        private final long projectId;
        private final Map<Long, McpProjectMcpServerRuntime> byServerId = new ConcurrentHashMap<>();

        private ProjectRuntime(long projectId) {
            this.projectId = projectId;
        }

        private void reload(List<McpServerView> servers) {
            Map<Long, McpProjectMcpServerRuntime> previous = new LinkedHashMap<>(byServerId);
            Map<String, String> env = appStateService.loadProjectEnvironmentVariables(projectId);
            for (McpServerView server : servers) {
                McpProjectMcpServerRuntime runtime = byServerId.get(server.id());
                if (runtime == null) {
                    runtime = McpProjectMcpServerRuntime.create(projectId, server, env, templateResolver, clientFactory,
                            McpProjectMcpServerRuntimeManager.this);
                    byServerId.put(server.id(), runtime);
                    runtime.reconnect();
                } else {
                    runtime.updateConfiguration(server, env);
                    runtime.reconnect();
                }
                previous.remove(server.id());
            }
            for (Map.Entry<Long, McpProjectMcpServerRuntime> removed : previous.entrySet()) {
                if (byServerId.remove(removed.getKey(), removed.getValue())) {
                    removed.getValue().close();
                }
            }
        }

        private List<DiscoveredServer> discoveredServers() {
            return byServerId.values().stream()
                    .map(server -> new DiscoveredServer(server.serverId(), server.serverName(), server.status(),
                            server.discoveredTools().stream()
                                    .map(tool -> new DiscoveredTool(tool.name(), tool.description(), tool.disabled()))
                                    .toList()))
                    .toList();
        }

        private boolean containsServer(long serverId) {
            return byServerId.containsKey(serverId);
        }

        private String serverName(long serverId) {
            McpProjectMcpServerRuntime runtime = byServerId.get(serverId);
            return runtime == null ? null : runtime.serverName();
        }

        private long projectId() {
            return projectId;
        }

        private McpProjectToolSnapshot snapshot(Set<Long> allowedServerIds) {
            List<ToolDefinition> definitions = new ArrayList<>();
            Map<String, McpProjectToolExecutor> executors = new LinkedHashMap<>();
            for (McpProjectMcpServerRuntime runtime : byServerId.values()) {
                if (!allowedServerIds.contains(runtime.serverId())) {
                    continue;
                }
                McpProjectToolSnapshot snapshot = runtime.snapshot(projectId);
                for (ToolDefinition definition : snapshot.toolDefinitions()) {
                    if (executors.putIfAbsent(definition.getName(),
                            snapshot.executors().get(definition.getName())) != null) {
                        throw new McpToolCollisionException("MCP tool name collision: " + definition.getName());
                    }
                    definitions.add(definition);
                }
            }
            return new McpProjectToolSnapshot(projectId, definitions, executors);
        }

        private String toolFingerprint() {
            return snapshot(byServerId.keySet()).toolDefinitions().stream().map(ToolDefinition::getName).sorted()
                    .reduce((left, right) -> left + "\u0000" + right).orElse("");
        }

        private Map<Long, McpRuntimeEvents.ConnectionStatus> connectionStatuses() {
            Map<Long, McpRuntimeEvents.ConnectionStatus> statuses = new LinkedHashMap<>();
            for (Map.Entry<Long, McpProjectMcpServerRuntime> entry : byServerId.entrySet()) {
                statuses.put(entry.getKey(), entry.getValue().status());
            }
            return Map.copyOf(statuses);
        }

        private void close() {
            Throwable failure = null;
            try {
                for (McpProjectMcpServerRuntime runtime : byServerId.values()) { // NOPMD - Teardown closes them.
                    try {
                        runtime.close();
                    } catch (RuntimeException | Error closeFailure) {
                        if (failure == null) {
                            failure = closeFailure;
                        } else {
                            failure.addSuppressed(closeFailure);
                        }
                    }
                }
            } finally {
                byServerId.clear();
            }
            if (failure instanceof Error error) {
                throw error;
            }
            if (failure instanceof RuntimeException exception) {
                throw exception;
            }
        }
    }
}
