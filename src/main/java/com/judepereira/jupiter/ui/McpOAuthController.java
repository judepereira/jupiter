package com.judepereira.jupiter.ui;

import static com.judepereira.jupiter.config.McpOAuthCallbackConfig.CALLBACK_PATH;

import com.judepereira.jupiter.agent.mcp.McpOAuthService;
import com.judepereira.jupiter.agent.mcp.McpProjectMcpServerRuntimeManager;
import com.judepereira.jupiter.config.McpOAuthCallbackConfig.Callback;
import com.judepereira.jupiter.persistence.AppStateService;
import com.judepereira.jupiter.persistence.Persistence.McpServerView;
import com.judepereira.jupiter.ui.McpOAuthBrowser.Result;
import jakarta.servlet.http.HttpServletRequest;
import java.net.URI;
import lombok.RequiredArgsConstructor;
import lombok.extern.log4j.Log4j2;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;

@Log4j2
@Controller
@RequiredArgsConstructor
public class McpOAuthController {
    private static final String MANAGE = "/ui/settings/mcp/{serverId}/oauth";
    private static final URI SETTINGS = URI.create("/settings/mcp");

    private final Callback callback;
    private final McpOAuthService oauth;
    private final AppStateService appState;
    private final McpProjectMcpServerRuntimeManager runtimes;

    @PostMapping(MANAGE + "/connect")
    public ResponseEntity<Void> connect(@PathVariable long serverId, HttpServletRequest request) {
        if (callback.uri() == null) {
            return response(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        if (!McpOAuthBrowser.allowsPost(request, callback, true)) {
            return response(HttpStatus.FORBIDDEN).build();
        }
        try {
            URI authorization = oauth.begin(serverId, callback.uri(), McpOAuthBrowser.binding(request));
            // HTMX must not follow the authorization endpoint as an XHR.
            if ("true".equalsIgnoreCase(request.getHeader("HX-Request"))) {
                return response(HttpStatus.OK).header("HX-Redirect", authorization.toASCIIString()).build();
            }
            return redirect(authorization);
        } catch (RuntimeException e) {
            return operationFailure(request, e, "Could not start MCP OAuth authorization. Try again.", true);
        }
    }

    @GetMapping(CALLBACK_PATH)
    public ResponseEntity<Void> callback(HttpServletRequest request) {
        String binding = McpOAuthBrowser.binding(request);
        if (callback.uri() == null || binding == null || !"GET".equals(request.getMethod())
                || !CALLBACK_PATH.equals(request.getRequestURI())) {
            log.warn("MCP OAuth callback rejected without a valid browser session or callback configuration");
            return result(request,
                    new Result("MCP OAuth could not resume from this browser. Start again in Settings.", true), false);
        }
        long serverId;
        try {
            serverId = oauth.complete(singleParameter(request, "state"), binding, singleParameter(request, "code"),
                    singleParameter(request, "error"), singleParameter(request, "iss"));
        } catch (RuntimeException e) {
            return operationFailure(request, e, "Could not complete MCP OAuth authorization. Try connecting again.",
                    false);
        }
        return result(request,
                reload(serverId)
                        ? new Result("MCP OAuth connected.", false)
                        : new Result("MCP OAuth connected, but not all project runtimes reloaded.", true),
                false);
    }

    @PostMapping(MANAGE + "/disconnect")
    public ResponseEntity<Void> disconnect(@PathVariable long serverId, HttpServletRequest request) {
        if (!McpOAuthBrowser.allowsPost(request, callback, false)) {
            return response(HttpStatus.FORBIDDEN).build();
        }
        boolean revoked;
        try {
            if (appState.loadMcpServer(serverId).oauth() == null) {
                return result(request, new Result("This server is not configured for MCP OAuth.", true), true);
            }
            revoked = oauth.disconnect(serverId);
        } catch (RuntimeException e) {
            return operationFailure(request, e, "Could not disconnect MCP OAuth. Try again.", true);
        }
        boolean reloaded = reload(serverId);
        String message = "MCP OAuth disconnected.";
        if (!revoked) {
            message += " Remote token revocation failed; revoke access with the provider if needed.";
        }
        if (!reloaded) {
            message += " Not all project runtimes reloaded.";
        }
        return result(request, new Result(message, !revoked || !reloaded), true);
    }

    private boolean reload(long serverId) {
        McpServerView server;
        try {
            server = appState.loadMcpServer(serverId);
        } catch (RuntimeException e) {
            log.warn("Could not load MCP server {} for runtime reload ({})", serverId, e.getClass().getSimpleName());
            return false;
        }
        boolean reloaded = true;
        for (long projectId : server.exposedProjectIds()) {
            try {
                runtimes.reloadProject(projectId);
            } catch (RuntimeException e) {
                log.warn("Could not reload MCP project {} after OAuth change ({})", projectId,
                        e.getClass().getSimpleName());
                reloaded = false;
            }
        }
        return reloaded;
    }

    private ResponseEntity<Void> operationFailure(HttpServletRequest request, RuntimeException error, String message,
            boolean allowHtmx) {
        log.warn("MCP OAuth operation failed ({})", error.getClass().getSimpleName());
        return result(request, new Result(message, true), allowHtmx);
    }

    private static String singleParameter(HttpServletRequest request, String name) {
        String[] values = request.getParameterValues(name);
        if (values == null) {
            return null;
        }
        if (values.length != 1) {
            throw new IllegalArgumentException("Ambiguous OAuth callback");
        }
        return values[0];
    }

    private static ResponseEntity<Void> result(HttpServletRequest request, Result result, boolean allowHtmx) {
        McpOAuthBrowser.setResult(request, result);
        if (allowHtmx && "true".equalsIgnoreCase(request.getHeader("HX-Request"))) {
            return response(HttpStatus.OK).header("HX-Redirect", SETTINGS.toString()).build();
        }
        return redirect(SETTINGS);
    }

    private static ResponseEntity<Void> redirect(URI uri) {
        return response(HttpStatus.SEE_OTHER).location(uri).build();
    }

    private static ResponseEntity.BodyBuilder response(HttpStatus status) {
        return ResponseEntity.status(status).header(HttpHeaders.CACHE_CONTROL, "no-store").header("Referrer-Policy",
                "no-referrer");
    }
}
