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

## Authentication

MCP servers can use either static request headers or OAuth. Static headers continue to work as before: configure the
header names and values in the server entry, using environment placeholders for secrets where appropriate. OAuth is an
alternative for servers that support OAuth bearer authorization; it cannot be combined with an `Authorization` header.

To use OAuth, enable **Use OAuth for this server** in the MCP server catalogue and apply the changes before connecting.
The server URL must be an absolute HTTPS URL with a public DNS hostname (not an IP address, private/local address, or
environment placeholder). OAuth endpoints must also resolve to public addresses. Jupiter rejects private and reserved
network destinations.

Set an OAuth client ID if the MCP provider has issued a public client ID for Jupiter. Leave it blank to use dynamic
client registration when the provider supports public registration. A client secret is not configured in Jupiter.

OAuth authorization happens in your browser and returns to Jupiter's callback. Jupiter and the browser must share the
same browser session through the redirect; start and complete authorization in the same browser with cookies enabled. If
you use a reverse proxy, it must pass the session cookie and route the public HTTPS callback to Jupiter. A proxy
login/challenge can interrupt the redirect or prevent the browser session from reaching Jupiter. Jupiter's own HTTP
Basic authentication also protects the callback and can interfere with the browser redirect, so OAuth deployments need a
trusted access path that allows the callback request to reach the app with its session cookie intact.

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
