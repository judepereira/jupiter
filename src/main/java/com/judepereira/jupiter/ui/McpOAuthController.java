package com.judepereira.jupiter.ui;

import com.judepereira.jupiter.agent.mcp.McpProjectMcpServerRuntimeManager;
import com.judepereira.jupiter.agent.mcp.oauth.McpOAuthException;
import com.judepereira.jupiter.agent.mcp.oauth.McpOAuthService;
import com.judepereira.jupiter.config.RequestOrigin;
import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence.McpAuthType;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

@Log4j2
@Controller
public class McpOAuthController {
    private static final String CALLBACK_PATH = "/ui/settings/mcp/oauth/callback";
    private static final String BINDING = McpOAuthController.class.getName() + ".binding";
    private final AppStateService appState;
    private final McpOAuthService oauth;
    private final McpProjectMcpServerRuntimeManager runtime;
    private final SecureRandom random = new SecureRandom();

    public McpOAuthController(AppStateService appState, McpOAuthService oauth,
            McpProjectMcpServerRuntimeManager runtime) {
        this.appState = appState;
        this.oauth = oauth;
        this.runtime = runtime;
    }

    @PostMapping("/ui/settings/mcp/oauth/{id}/connect")
    public String connect(@PathVariable long id, @RequestParam(required = false) String issuer,
            HttpServletRequest request, HttpServletResponse response, Model model) throws IOException {
        protect(request);
        response.setHeader("Cache-Control", "no-store");
        McpServerView server = server(id);
        if (server.authType() != McpAuthType.OAUTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        try {
            URI callback = callbackUri(request);
            response.sendRedirect(
                    oauth.begin(id, callback, createBinding(request.getSession(true)), issuer).toString());
            return null;
        } catch (McpOAuthException e) {
            if (e.kind() == McpOAuthException.Kind.ISSUER_SELECTION) {
                model.addAttribute("serverId", id);
                model.addAttribute("issuerChoices", e.issuerChoices());
                return "fragments/mcp-oauth-issuer-picker";
            }
            if (e.kind() == McpOAuthException.Kind.DISCOVERY) {
                log.error("MCP OAuth discovery failed for server {}: {}", id, e.getMessage());
                response.setStatus(HttpStatus.BAD_REQUEST.value());
                model.addAttribute("discoveryError", e.getMessage());
                return "fragments/mcp-oauth-discovery-error";
            }
            log.error("Failed to launch OAuth sign in!", e);
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "OAuth connection could not be started.");
        }
    }

    @PostMapping("/ui/settings/mcp/oauth/{id}/disconnect")
    public String disconnect(@PathVariable long id, HttpServletRequest request, HttpServletResponse response) {
        protect(request);
        response.setHeader("Cache-Control", "no-store");
        McpServerView server = server(id);
        if (server.authType() != McpAuthType.OAUTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        appState.disconnectMcpOAuth(id);
        reload(server);
        return "redirect:/?settings=mcp";
    }

    @GetMapping(CALLBACK_PATH)
    public String callback(@RequestParam(required = false) String state, @RequestParam(required = false) String iss,
            @RequestParam(required = false) String code, @RequestParam(required = false) String error,
            HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("Referrer-Policy", "no-referrer");
        try {
            URI callback = callbackUri(request);
            long serverId = oauth.complete(callback, existingBinding(request.getSession(false)), state, iss, code,
                    error);
            McpServerView server = server(serverId);
            CompletableFuture.runAsync(() -> reload(server));
        } catch (RuntimeException exception) {
            return "redirect:/?settings=mcp&oauth=failed";
        }
        return "redirect:/?settings=mcp&oauth=connected";
    }

    private McpServerView server(long id) {
        return appState.listMcpServers().stream().filter(value -> value.id() == id).findFirst()
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
    }

    private void reload(McpServerView server) {
        server.exposedProjectIds().forEach(runtime::reloadProject);
    }

    private String createBinding(HttpSession session) {
        synchronized (session) {
            String value = (String) session.getAttribute(BINDING);
            if (value == null) {
                byte[] bytes = new byte[32];
                random.nextBytes(bytes);
                value = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
                session.setAttribute(BINDING, value);
            }
            return value;
        }
    }

    private String existingBinding(HttpSession session) {
        if (session == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        return (String) session.getAttribute(BINDING);
    }

    private URI callbackUri(HttpServletRequest request) {
        String scheme = request.getScheme();
        if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String host = request.getServerName();
        int port = request.getServerPort();
        if (host == null || !host.matches(
                "(?i)(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)(?:\\.(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?))*|\\[[0-9a-f:]+\\]")
                || port < 1 || port > 65535) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        String normalizedHost = host.startsWith("[") && host.endsWith("]")
                ? host.substring(1, host.length() - 1)
                : host;
        try {
            String normalizedScheme = scheme.toLowerCase(Locale.ROOT);
            int defaultPort = "https".equals(normalizedScheme) ? 443 : 80;
            return new URI(normalizedScheme, null, normalizedHost, port == defaultPort ? -1 : port,
                    (request.getContextPath() == null ? "" : request.getContextPath()) + CALLBACK_PATH, null, null);
        } catch (URISyntaxException exception) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    private void protect(HttpServletRequest request) {
        String site = request.getHeader("Sec-Fetch-Site");
        String origin = request.getHeader("Origin");
        boolean strict = origin != null;
        if (origin == null) {
            origin = request.getHeader("Referer");
        }
        if ("cross-site".equalsIgnoreCase(site) || origin == null) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
        try {
            URI uri = URI.create(origin);
            if (!RequestOrigin.matches(uri, request) || uri.getRawUserInfo() != null || strict
                    && (!uri.getRawPath().isEmpty() || uri.getRawQuery() != null || uri.getRawFragment() != null)) {
                throw new ResponseStatusException(HttpStatus.FORBIDDEN);
            }
        } catch (IllegalArgumentException exception) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }
}
