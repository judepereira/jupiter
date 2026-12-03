package com.judepereira.jupiter.ui;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.judepereira.jupiter.config.McpOAuthCallbackConfig.Callback;
import java.net.URI;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.ui.ExtendedModelMap;

class McpOAuthBrowserTests {
    @Test
    void post_requires_cookie_bound_session_csrf_and_trusted_origin() {
        var callback = mock(Callback.class);
        when(callback.matchesOrigin(any())).thenAnswer(
                invocation -> "https://app.example.test".equals(invocation.getArgument(0, URI.class).toString()));
        var request = new MockHttpServletRequest();
        var response = new MockHttpServletResponse();
        var model = new ExtendedModelMap();
        McpOAuthBrowser.prepareSettings(request, response, model);
        String csrf = (String) model.get("mcpCsrf");
        request.setMethod("POST");
        request.setParameter("mcpCsrf", csrf);
        request.addHeader("Origin", "https://app.example.test");
        request.addHeader("Sec-Fetch-Site", "same-origin");
        assertTrue(McpOAuthBrowser.allowsPost(request, callback, true));
        request.setParameter("mcpCsrf", "wrong");
        assertFalse(McpOAuthBrowser.allowsPost(request, callback, true));
        request.setParameter("mcpCsrf", csrf);
        request.removeHeader("Origin");
        request.addHeader("Origin", "https://attacker.example");
        assertFalse(McpOAuthBrowser.allowsPost(request, callback, true));

        MockHttpServletRequest withoutCookie = new MockHttpServletRequest();
        withoutCookie.setSession(request.getSession());
        withoutCookie.setRequestedSessionIdFromCookie(false);
        withoutCookie.setParameter("mcpCsrf", csrf);
        withoutCookie.addHeader("Origin", "https://app.example.test");
        assertFalse(McpOAuthBrowser.allowsPost(withoutCookie, callback, true));
    }

    @Test
    void callback_result_is_one_time_and_never_uses_user_redirect() {
        var request = new MockHttpServletRequest();
        McpOAuthBrowser.setResult(request, new McpOAuthBrowser.Result("connected", false));
        assertEquals("connected", McpOAuthBrowser.takeResult(request).message());
        assertNull(McpOAuthBrowser.takeResult(request));
    }
}
