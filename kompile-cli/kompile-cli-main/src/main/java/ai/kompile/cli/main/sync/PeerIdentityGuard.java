/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main.sync;

import ai.kompile.cli.common.registry.KompileHomeIdentity;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

/**
 * Single source of truth for distinguishing valid remote/separate-profile peers from
 * self-pointing or duplicate Kompile instances sharing the same Kompile home directory.
 */
public final class PeerIdentityGuard {

    private PeerIdentityGuard() { }

    public record Validation(boolean valid, boolean selfPeer, String duplicateOf, String reason) {
        public static Validation ok() {
            return new Validation(true, false, null, null);
        }

        public static Validation self(String reason) {
            return new Validation(false, true, null, reason);
        }

        public static Validation duplicate(String otherPeerName, String reason) {
            return new Validation(false, false, otherPeerName, reason);
        }
    }

    /** Returns the local profile's TLS SHA-256 fingerprint (lowercase), or empty string if uninitialized. */
    public static String localFingerprint(Path kompileHome) {
        if (kompileHome == null) return "";
        Path idDir = KompileHomeIdentity.canonicalize(kompileHome).resolve("peer/identity");
        Path ks = idDir.resolve("identity.p12");
        Path pw = idDir.resolve("password");
        if (!Files.isRegularFile(ks) || !Files.isRegularFile(pw)) {
            return "";
        }
        try {
            return normalizeFp(PeerTls.fingerprint(ks, pw));
        } catch (Exception ignored) {
            return "";
        }
    }

    /** Returns the persistent {@code homeId} UUID for {@code kompileHome}, creating it if needed. */
    public static String localHomeId(Path kompileHome) {
        if (kompileHome == null) return "";
        try {
            return KompileHomeIdentity.loadOrCreate(kompileHome).homeId();
        } catch (IOException ignored) {
            return KompileHomeIdentity.readIfPresent(kompileHome).orElse("");
        }
    }

    /**
     * Checks whether a remote peer's fingerprint or {@code homeId} refers to this same
     * Kompile home directory.
     */
    public static Validation evaluateRemotePeer(Path kompileHome, String remoteFingerprint, String remoteHomeId) {
        String localFp = localFingerprint(kompileHome);
        String peerFp = normalizeFp(remoteFingerprint);
        if (!localFp.isEmpty() && !peerFp.isEmpty() && localFp.equals(peerFp)) {
            return Validation.self("Target shares this Kompile home's TLS identity (same profile/duplicate instance).");
        }
        String localId = localHomeId(kompileHome);
        String peerId = remoteHomeId == null ? "" : remoteHomeId.trim();
        if (!localId.isEmpty() && !peerId.isEmpty() && localId.equals(peerId)) {
            return Validation.self("Target serves the exact same Kompile home directory (homeId=" + localId
                    + "). Instances sharing one Kompile folder are not valid sync peers.");
        }
        return Validation.ok();
    }

    /**
     * Evaluates a stored peer record against local Kompile home identity and other registered peers
     * to flag self-pointing peers and duplicate registrations pointing at the same target.
     */
    public static Validation evaluateStoredPeer(Path kompileHome,
                                                String peerName,
                                                ObjectNode peerRecord,
                                                Map<String, ObjectNode> allPeers) {
        if (peerRecord == null) return Validation.ok();
        String fp = normalizeFp(peerRecord.path("fingerprint").asText(""));
        String remoteHomeId = peerRecord.path("remoteHomeId").asText("").trim();
        Validation selfCheck = evaluateRemotePeer(kompileHome, fp, remoteHomeId);
        if (!selfCheck.valid()) {
            return selfCheck;
        }
        if (allPeers != null && (!fp.isEmpty() || !remoteHomeId.isEmpty())) {
            for (Map.Entry<String, ObjectNode> entry : allPeers.entrySet()) {
                String otherName = entry.getKey();
                if (otherName == null || otherName.equals(peerName)) continue;
                ObjectNode other = entry.getValue();
                if (other == null) continue;
                String otherFp = normalizeFp(other.path("fingerprint").asText(""));
                String otherHomeId = other.path("remoteHomeId").asText("").trim();
                if (!fp.isEmpty() && fp.equals(otherFp)) {
                    return Validation.duplicate(otherName,
                            "Duplicate peer: shares the same TLS identity as '" + otherName + "'.");
                }
                if (!remoteHomeId.isEmpty() && remoteHomeId.equals(otherHomeId)) {
                    return Validation.duplicate(otherName,
                            "Duplicate peer: points to the same Kompile home (homeId=" + remoteHomeId
                                    + ") as '" + otherName + "'.");
                }
            }
        }
        return Validation.ok();
    }

    /** Convenience check for a single stored peer record without cross-peer duplicate scan. */
    public static boolean isSelfPeer(Path kompileHome, ObjectNode peerRecord) {
        if (peerRecord == null) return false;
        return evaluateRemotePeer(kompileHome,
                peerRecord.path("fingerprint").asText(""),
                peerRecord.path("remoteHomeId").asText("")).selfPeer();
    }

    private static String normalizeFp(String fp) {
        return fp == null ? "" : fp.trim().toLowerCase(Locale.ROOT);
    }
}
