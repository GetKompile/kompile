/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.auth.oauth;

import ai.kompile.cli.main.chat.ClipboardUtil;
import org.jline.terminal.Terminal;

import java.net.URI;

/**
 * Renders an OAuth authorization URL so a terminal can copy it without a text
 * selection: the URL is printed alone on its line — as an OSC 8 hyperlink where
 * the terminal supports it, so right-click offers "Copy Link Address" — and is
 * also placed on the system clipboard (OSC 52, then native helpers).
 */
public final class OAuthUrlDisplay {
    private static final String LINK_END = "\033\\";
    private static final String LINK_RESET = "\033]8;;" + LINK_END;
    private static final String DUMB = "dumb";

    private OAuthUrlDisplay() {
    }

    /**
     * Print {@code instructions} (verbatim, when present), then the URL alone on
     * its own line, then the clipboard outcome.
     */
    public static void print(URI url, String instructions, Terminal terminal) {
        if (instructions != null && !instructions.isBlank()) {
            System.out.println(instructions);
        }
        String target = url.toString();
        if (supportsHyperlinks(terminal)) {
            System.out.println("\033]8;;" + target + LINK_END + target + LINK_RESET);
        } else {
            System.out.println(target);
        }
        ClipboardUtil.CopyResult result = ClipboardUtil.copyToClipboard(target, terminal);
        String status = ClipboardUtil.describe(result, target.length());
        if (result != ClipboardUtil.CopyResult.COPIED) {
            status += " — right-click the URL above to copy it";
        }
        System.out.println(status);
    }

    private static boolean supportsHyperlinks(Terminal terminal) {
        if (terminal != null) {
            String type = terminal.getType();
            return type != null && !DUMB.equals(type);
        }
        return System.console() != null;
    }
}
