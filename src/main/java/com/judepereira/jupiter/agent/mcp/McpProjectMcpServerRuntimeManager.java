package com.judepereira.jupiter.agent.mcp;

import com.judepereira.jupiter.agent.llm.dto.ToolDefinition;
import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import com.judepereira.jupiter.security.RuntimeEnvironment;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import lombok.extern.log4j.Log4j2;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

@Log4j2
@Service
public class McpProjectMcpServerRuntimeManager {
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
    private final Map<Long, String> projectToolFingerprints = new ConcurrentHashMap<>();
    private final Set<Long> reloadingProjects = ConcurrentHashMap.newKeySet();

    public synchronized void reloadProject(long projectId) {
        List<McpServerView> servers = appStateService.loadEnabledMcpServersForProject(projectId);
        ProjectRuntime runtime = runtimes.computeIfAbsent(projectId, ProjectRuntime::new);
        reloadingProjects.add(projectId);
        try {
            runtime.reload(servers);
        } finally {
            reloadingProjects.remove(projectId);
        }

        applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpRuntimeChanged(projectId));

        String fingerprint = runtime.toolFingerprint();
        String previousFingerprint = projectToolFingerprints.put(projectId, fingerprint);
        if (previousFingerprint != null && !previousFingerprint.equals(fingerprint)) {
            applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpToolsChanged(projectId));
        }
    }

    public synchronized void reloadVisibleProjects() {
        for (var project : appStateService.loadViewData().projects()) {
            if (project == null) {
                continue;
            }
            reloadProject(project.id());
        }
    }

    public synchronized void initializeVisibleProjects() {
        reloadVisibleProjects();
    }

    public synchronized McpProjectToolSnapshot snapshot(long projectId) {
        ProjectRuntime runtime = runtimes.get(projectId);
        if (runtime == null) {
            return new McpProjectToolSnapshot(projectId, List.of(), Map.of());
        }
        return runtime.snapshot();
    }

    public record DiscoveredServer(long serverId, String serverName, McpRuntimeEvents.ConnectionStatus status,
            List<DiscoveredTool> tools) {
    }

    public record DiscoveredTool(String name, String description, boolean disabled) {
    }

    public synchronized List<DiscoveredServer> discoveredServers() {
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
            case AUTHORIZATION_REQUIRED -> 4;
            case READY -> 3;
            case CONNECTING -> 2;
            case FAILED -> 1;
            case CLOSED -> 0;
        };
    }

    public synchronized Map<Long, McpRuntimeEvents.ConnectionStatus> connectionStatuses(long projectId) {
        ProjectRuntime runtime = runtimes.get(projectId);
        if (runtime == null) {
            return Map.of();
        }
        return runtime.connectionStatuses();
    }

    public synchronized void closeProject(long projectId) {
        ProjectRuntime runtime = runtimes.remove(projectId);
        projectToolFingerprints.remove(projectId);
        reloadingProjects.remove(projectId);
        if (runtime != null) {
            runtime.close();
        }
    }

    private final class ProjectRuntime implements McpProjectMcpServerRuntime.McpRuntimeListener {
        private final long projectId;
        private final Map<Long, McpProjectMcpServerRuntime> byServerId = new LinkedHashMap<>();

        private ProjectRuntime(long projectId) {
            this.projectId = projectId;
        }

        private void reload(List<McpServerView> servers) {
            Map<Long, McpProjectMcpServerRuntime> next = new LinkedHashMap<>();
            Map<String, String> env = appStateService.loadProjectEnvironmentVariables(projectId);
            for (McpServerView server : servers) {
                McpProjectMcpServerRuntime runtime = byServerId.get(server.id());
                if (runtime == null) {
                    runtime = McpProjectMcpServerRuntime.connect(server, env, templateResolver, clientFactory, this);
                } else {
                    runtime.updateConfiguration(server, env);
                    runtime.reconnect();
                }
                next.put(server.id(), runtime);
            }
            for (Map.Entry<Long, McpProjectMcpServerRuntime> entry : byServerId.entrySet()) {
                if (!next.containsKey(entry.getKey())) {
                    entry.getValue().close();
                }
            }
            byServerId.clear();
            byServerId.putAll(next);
        }

        private List<DiscoveredServer> discoveredServers() {
            return byServerId.values().stream()
                    .map(server -> new DiscoveredServer(server.serverId(), server.serverName(), server.status(),
                            server.discoveredTools().stream()
                                    .map(tool -> new DiscoveredTool(tool.name(), tool.description(), tool.disabled()))
                                    .toList()))
                    .toList();
        }

        @Override
        public void onStatusChanged(long serverId, String serverName, McpRuntimeEvents.ConnectionStatus status,
                String message) {
            applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpServerStatusChanged(projectId,
                    serverId, serverName, status, message));
        }

        @Override
        public void onToolsChanged(long serverId) {
            if (!reloadingProjects.contains(projectId)) {
                applicationEventPublisher.publishEvent(new McpRuntimeEvents.ProjectMcpToolsChanged(projectId));
            }
        }

        private McpProjectToolSnapshot snapshot() {
            List<ToolDefinition> definitions = new ArrayList<>();
            Map<String, McpProjectToolExecutor> executors = new LinkedHashMap<>();
            for (McpProjectMcpServerRuntime runtime : byServerId.values()) {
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
            return snapshot().toolDefinitions().stream().map(ToolDefinition::getName).sorted()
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
            for (McpProjectMcpServerRuntime runtime : byServerId.values()) {
                runtime.close();
            }
            byServerId.clear();
        }
    }
}
