/*
 * Copyright 2025 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat.mcp;

import java.io.IOException;

/**
 * A deliberate client-side cancellation of an MCP request (the user's cancel key),
 * not a transport failure. Carrying it as its own type lets callers distinguish
 * "the server was told to stop and its outcome is known" from a lost, possibly
 * mutating request whose outcome remains unknown.
 */
public class McpCancelledException extends IOException {
    public McpCancelledException(String message) {
        super(message);
    }

    public McpCancelledException(String message, Throwable cause) {
        super(message, cause);
    }
}
