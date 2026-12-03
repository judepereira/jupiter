package com.judepereira.jupiter.ui;

import com.judepereira.jupiter.config.McpOAuthCallbackConfig.Callback;
import com.judepereira.jupiter.config.RequestOrigin;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.UUID;
import org.springframework.ui.Model;

final class McpOAuthBrowser {
    private static final String BROWSER = McpOAuthBrowser.class.getName() + ".browser";
    private static final String RESULT = McpOAuthBrowser.class.getName() + ".result";

    private McpOAuthBrowser() {
    }

    static void prepareSettings(HttpServletRequest request, HttpServletResponse response, Model model) {
        response.setHeader("Cache-Control", "no-store");
        HttpSession session = request.getSession();
        synchronized (session) {
            Browser browser = (Browser) session.getAttribute(BROWSER);
            if (browser == null) {
                browser = new Browser(UUID.randomUUID().toString(), UUID.randomUUID().toString());
                session.setAttribute(BROWSER, browser);
            }
            model.addAttribute("mcpCsrf", browser.csrf());
        }
    }

    static String binding(HttpServletRequest request) {
        Browser browser = browser(request);
        return browser == null ? null : browser.binding();
    }

    static boolean allowsPost(HttpServletRequest request, Callback callback, boolean requireCallbackOrigin) {
        Browser browser = browser(request);
        String submitted = request.getParameter("mcpCsrf");
        String fetchSite = request.getHeader("Sec-Fetch-Site");
        if (browser == null || submitted == null || submitted.length() != browser.csrf().length()
                || !MessageDigest.isEqual(browser.csrf().getBytes(StandardCharsets.US_ASCII),
                        submitted.getBytes(StandardCharsets.UTF_8))
                || (fetchSite != null && !"same-origin".equalsIgnoreCase(fetchSite))) {
            return false;
        }
        String origin = request.getHeader("Origin");
        String supplied = origin == null ? request.getHeader("Referer") : origin;
        if (supplied == null) {
            return false;
        }
        try {
            URI uri = URI.create(supplied);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || (origin != null
                    && (!uri.getRawPath().isEmpty() || uri.getRawQuery() != null || uri.getRawFragment() != null))) {
                return false;
            }
            return (callback != null && callback.matchesOrigin(uri))
                    || (!requireCallbackOrigin && RequestOrigin.matches(uri, request));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static void setResult(HttpServletRequest request, Result result) {
        request.getSession().setAttribute(RESULT, result);
    }

    static Result takeResult(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session == null) {
            return null;
        }
        synchronized (session) {
            Result result = (Result) session.getAttribute(RESULT);
            session.removeAttribute(RESULT);
            return result;
        }
    }

    private static Browser browser(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        return session == null || !request.isRequestedSessionIdFromCookie()
                ? null
                : (Browser) session.getAttribute(BROWSER);
    }

    private record Browser(String csrf, String binding) {
    }

    record Result(String message, boolean warning) {
    }
}
