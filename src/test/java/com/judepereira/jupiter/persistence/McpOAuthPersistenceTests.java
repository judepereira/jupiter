package com.judepereira.jupiter.persistence;

import static org.junit.jupiter.api.Assertions.*;

import com.judepereira.jupiter.persistence.Persistence.McpOAuthCredentials;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class McpOAuthPersistenceTests {
    @Test
    void credentialsAreEncryptedAndBoundToOAuthConfigurationVersion() {
        var context = TestAppStateSupport.appStateContext(event -> {
        });
        var appState = context.service();
        var server = appState.createMcpServerWithAuth("OAuth test", "https://mcp.example.test/api", true, List.of(),
                List.of(), true, null);
        var credentials = new McpOAuthCredentials("https://mcp.example.test/api", "https://auth.example.test",
                "https://auth.example.test/token", null, "client", "secret-access", "secret-refresh",
                Instant.now().plusSeconds(3600));

        assertTrue(appState.saveMcpOAuthCredentials(server.id(), server.oauth().version(), credentials));
        assertEquals(credentials,
                appState.loadMcpOAuthCredentials(server.id(), server.oauth().version()).orElseThrow());
        String stored = new JdbcTemplate(context.dataSource()).queryForObject(
                "SELECT credentials_json FROM mcp_server_oauth WHERE mcp_server_id = ?", String.class, server.id());
        assertNotNull(stored);
        assertFalse(stored.contains("secret-access"));
        assertFalse(stored.contains("secret-refresh"));

        var updated = appState.updateMcpServerWithAuth(server.id(), server.name(), "https://mcp.example.test/other",
                true, List.of(), List.of(), true, null);
        assertNotEquals(server.oauth().version(), updated.oauth().version());
        assertTrue(appState.loadMcpOAuthCredentials(server.id(), updated.oauth().version()).isEmpty());
        assertFalse(appState.saveMcpOAuthCredentials(server.id(), server.oauth().version(), credentials));
    }
}
