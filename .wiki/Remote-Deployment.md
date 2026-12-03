Remote access is a primary use case for Jupiter, but remote does not have to mean publicly exposed to the internet.

## Recommended Setup: Private Network

Run Jupiter on the machine containing your repositories, then expose port `7272` only over a trusted network or VPN.
Tailscale is an option, but Jupiter does not depend on it.

## Public Deployment

If Jupiter must be internet-accessible, enable HTTP authentication and put it behind HTTPS.

Set a non-empty password:

```bash
JUPITER_HTTP_AUTH_PASSWORD='use-a-strong-secret'
```

The default username is `jupiter`; change it with `JUPITER_HTTP_AUTH_USERNAME`.

Authentication protects everything except `GET /health`.

## Outbound MCP OAuth

To authorize an outbound MCP server from **Settings → MCP Servers**, configure Jupiter's public callback URL in the
application environment:

```bash
JUPITER_MCP_OAUTH_CALLBACK_URI=https://jupiter.example.com/ui/settings/mcp/oauth/callback
```

Use the externally reachable HTTPS URL and the exact callback path shown above. Register that same URL with the OAuth
provider when required. For local development only, loopback HTTP callback URLs are also supported.

The OAuth redirect must return to the same browser session that started authorization. Keep cookies enabled, and make
sure your reverse proxy forwards them and routes the callback path to Jupiter. Jupiter's HTTP Basic authentication also
protects the callback, while a reverse proxy's own Basic-auth/login challenge can prevent OAuth from completing.
Configure a trusted access path that lets the browser's callback reach Jupiter with the session cookie intact; do not
expose the callback or the rest of Jupiter to untrusted users. See [MCP Servers](MCP-Servers) for supported MCP server
URLs and authentication modes.

## Reverse Proxy Requirements

A TLS-terminating reverse proxy must support:

- normal HTTP requests
- long-lived Server-Sent Events
- WebSocket upgrades for terminals

Avoid aggressive buffering and short idle timeouts on streaming routes.

Basic authentication does not encrypt traffic, so use HTTPS outside a trusted local network.

## Trust Model

Anyone who can access Jupiter can run agents and use an interactive shell against your source environment. Do not share
one instance between mutually untrusted users.

## Health Checks

Jupiter exposes an unauthenticated probe endpoint:

```http
GET /health
```

A healthy response is:

```json
{"status":"UP"}
```

`UP` means the web application handled the request. It does not verify Git, model providers, repositories, or MCP
servers.

## Backups

Back up `~/.jupiter/jupiter.sqlite` and its matching encryption key separately. See
[Storage and Backups](Storage-and-Backups).
