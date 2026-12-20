/*
 *   Copyright 2026 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 */
package ai.kompile.cli.main.sync;

import java.util.Optional;

/**
 * Routable address of a coordination agent that lives on a paired peer host:
 * {@code peer__<peerName>__<sessionId>}.
 *
 * <p>It is a valid coordination session id (letters, digits, '.', '_' and '-'), so mail relayed
 * from a peer carries it as its sender, and the recipient answers with a plain
 * {@code edit_coordinator send_message target_session_id=<from>} — the coordinator recognises the
 * prefix and forwards the reply over the authenticated peer link instead of a local mailbox.</p>
 */
public final class PeerAgentAddress {

    public static final String PREFIX = "peer__";
    private static final String SEPARATOR = "__";
    private static final String COMPONENT = "[A-Za-z0-9._-]+";
    private static final int MAX_LENGTH = 160;

    /** A parsed address: the local peer-store name of the host, and the agent's session id there. */
    public record Parsed(String peer, String sessionId) { }

    private PeerAgentAddress() { }

    /**
     * The address for {@code sessionId} on {@code peer}, or null when either part cannot be
     * encoded unambiguously (unsafe characters, a peer name containing {@code __}, or too long).
     */
    public static String format(String peer, String sessionId) {
        if (peer == null || sessionId == null) return null;
        String p = peer.trim();
        String s = sessionId.trim();
        if (p.isEmpty() || s.isEmpty() || !p.matches(COMPONENT) || !s.matches(COMPONENT)
                || p.contains(SEPARATOR) || p.startsWith("_") || p.endsWith("_")) {
            return null;
        }
        String address = PREFIX + p + SEPARATOR + s;
        return address.length() > MAX_LENGTH ? null : address;
    }

    /** Parse {@code address}; empty when it is not a peer agent address. */
    public static Optional<Parsed> parse(String address) {
        if (address == null) return Optional.empty();
        String a = address.trim();
        if (!a.startsWith(PREFIX) || a.length() > MAX_LENGTH || !a.matches(COMPONENT)) return Optional.empty();
        String rest = a.substring(PREFIX.length());
        int split = rest.indexOf(SEPARATOR);
        if (split <= 0 || split + SEPARATOR.length() >= rest.length()) return Optional.empty();
        String peer = rest.substring(0, split);
        String session = rest.substring(split + SEPARATOR.length());
        return Optional.of(new Parsed(peer, session));
    }

    public static boolean isPeerAddress(String address) {
        return parse(address).isPresent();
    }
}
