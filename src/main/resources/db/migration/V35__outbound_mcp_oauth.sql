CREATE TABLE mcp_server_oauth (
    mcp_server_id INTEGER PRIMARY KEY REFERENCES mcp_servers(id) ON DELETE CASCADE,
    version TEXT NOT NULL,
    client_id TEXT,
    credentials_json TEXT
);
