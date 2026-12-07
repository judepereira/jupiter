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

When connecting an OAuth server, Jupiter first discovers its protected-resource metadata. If discovery fails, the
connection page shows the safe diagnostic returned for that failure; check the server URL and its metadata endpoint,
then correct the settings and try connecting again. Issuer selection, when needed, is a separate step and is not an
error.

## Tool-Name Collisions

Tool names must be unique across connected MCP servers. If two servers expose the same effective tool name, Jupiter
reports the collision instead of choosing one silently.
