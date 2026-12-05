Jupiter can attach remote MCP servers and expose their tools only to the projects you choose.

![MCP server settings](images/mcp-servers.png)

## Server Catalogue

Each entry has:

- a name
- URL
- enabled state
- request headers
- the projects allowed to use it

The catalogue and each server's tool exclusions are global; exposure is project-specific. In **Tool access**, discovered
tools are enabled by default and can be individually disabled. If a server has not connected yet, apply its settings and
reconnect to discover tools. Saved exclusions remain in effect if a tool is temporarily unavailable or its name
disappears.

## OAuth 2.0

For an OAuth-protected server, select **OAuth 2.0**, enter its public HTTPS MCP URL, choose the projects that may use
it, and apply the settings. Jupiter discovers the authorization server and performs Dynamic Client Registration (DCR);
you do not supply a client ID or secret. Use **Connect** to authorize in your browser. **Reconnect** starts a fresh
authorization, and **Disconnect** removes Jupiter's locally stored OAuth credentials; it does not revoke them at the
provider.

Jupiter supports OAuth 2 via Dynamic Client Registration (DCR) with PKCE S256. The provider must offer compatible
metadata and registration; this does not imply compatibility with every OAuth provider. Basic (header-based)
authentication remains available for servers that use it.

OAuth credentials are shared across projects using the same configured MCP server. OAuth state, including credentials,
is encrypted in Jupiter's state database; retain the matching `JUPITER_ENCRYPTION_KEY` to recover it. OAuth discovery,
registration, authorization, token, and MCP requests require outbound connectivity from Jupiter to the HTTPS endpoints
advertised by the MCP server and its authorization server. Jupiter rejects OAuth endpoints whose DNS does not resolve to
public addresses. Jupiter uses the effective HTTPS servlet request to register, authorize, and exchange the same
callback URI, including a non-default port when present. For deployments behind a TLS-terminating reverse proxy, see
[Remote Deployment](Remote-Deployment) for secure forwarded-header requirements.

## Environment Placeholders

URLs and header values can contain placeholders like this:

```text
${env.VARIABLE_NAME}
```

Project environment variables are checked first, with host/runtime environment values available as fallbacks.

Missing values fail resolution. For secrets, prefer environment variables rather than hard-coding tokens into URLs or
headers. Either ways, there is no way a rogue agent can get access to these, since they are stored encrypted, and are
never exposed to the agent's `run_command` tool, unless explicitly whitelisted.

## Runtime Behaviour

Enabled servers connect for projects with access. Configuration changes reconnect the affected project integrations.
Tool-list changes are picked up automatically.

## Tool-Name Collisions

Tool names must be unique across connected MCP servers. If two servers expose the same effective tool name, Jupiter
reports the collision instead of choosing one silently.
