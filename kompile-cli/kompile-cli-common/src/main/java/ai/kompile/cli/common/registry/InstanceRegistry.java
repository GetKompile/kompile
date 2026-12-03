/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.common.registry;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;

import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Registry for tracking running Kompile application instances.
 * Instances are stored as JSON files in {@code ~/.kompile/instances/}.
 */
public class InstanceRegistry {

    private static final Set<String> WEB_HARNESS_TYPES = Set.of(
            "chat-harness", "chat", "kompile-app-chat-harness", "kompile-app-chat");

    private static final ObjectMapper MAPPER = JsonUtils.newStandardMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    /**
     * Registers a running instance.
     */
    public static void register(InstanceInfo info) throws IOException {
        register(KompileHome.homeDirectory().toPath(), info);
    }

    /** Registers a running instance under an explicit Kompile home directory. */
    public static void register(Path kompileHome, InstanceInfo info) throws IOException {
        Path canonicalHome = KompileHomeIdentity.canonicalize(kompileHome);
        if (info.getKompileHome() == null || info.getKompileHome().isBlank()) {
            info.setKompileHome(canonicalHome.toString());
        }
        if (info.getHomeId() == null || info.getHomeId().isBlank()) {
            try {
                info.setHomeId(KompileHomeIdentity.loadOrCreate(canonicalHome).homeId());
            } catch (IOException ignored) {
                // Best-effort tagging.
            }
        }
        File dir = canonicalHome.resolve("instances").toFile();
        dir.mkdirs();
        File file = new File(dir, info.getName() + ".json");
        MAPPER.writeValue(file, info);
    }

    /**
     * Unregisters an instance by name.
     */
    public static void unregister(String name) {
        unregister(KompileHome.homeDirectory().toPath(), name);
    }

    /** Unregisters an instance by name under an explicit Kompile home directory. */
    public static void unregister(Path kompileHome, String name) {
        File file = new File(KompileHomeIdentity.canonicalize(kompileHome).resolve("instances").toFile(), name + ".json");
        if (file.exists()) {
            file.delete();
        }
    }

    /**
     * Gets instance info by name.
     */
    public static InstanceInfo get(String name) throws IOException {
        File file = new File(KompileHome.instancesDirectory(), name + ".json");
        if (!file.exists()) {
            return null;
        }
        return MAPPER.readValue(file, InstanceInfo.class);
    }

    /**
     * Lists all registered instances.
     */
    public static List<InstanceInfo> listAll() throws IOException {
        return listAll(KompileHome.homeDirectory().toPath());
    }

    /** Lists all registered instances under an explicit Kompile home directory. */
    public static List<InstanceInfo> listAll(Path kompileHome) throws IOException {
        File dir = KompileHomeIdentity.canonicalize(kompileHome).resolve("instances").toFile();
        List<InstanceInfo> instances = new ArrayList<>();
        if (!dir.exists()) {
            return instances;
        }
        File[] files = dir.listFiles((d, name) -> name.endsWith(".json"));
        if (files == null) {
            return instances;
        }
        for (File file : files) {
            try {
                instances.add(MAPPER.readValue(file, InstanceInfo.class));
            } catch (IOException e) {
                // Skip corrupt files
            }
        }
        instances.sort(Comparator.comparing(InstanceInfo::getName, Comparator.nullsLast(String::compareTo)));
        return instances;
    }

    /**
     * Lists currently live (running PID) instances sharing {@code kompileHome}.
     * Filters out dead processes so stale registry files never trigger false duplicate warnings.
     */
    public static List<InstanceInfo> listLive(Path kompileHome) throws IOException {
        Path canonicalHome = KompileHomeIdentity.canonicalize(kompileHome);
        String expectedHomeId = KompileHomeIdentity.readIfPresent(canonicalHome).orElse(null);
        List<InstanceInfo> live = new ArrayList<>();
        for (InstanceInfo info : listAll(canonicalHome)) {
            if (info == null || info.getPid() <= 0) continue;
            boolean pidAlive = ProcessHandle.of(info.getPid())
                    .map(ProcessHandle::isAlive)
                    .orElse(false);
            if (!pidAlive) continue;
            boolean sameHome = (info.getHomeId() == null || expectedHomeId == null || expectedHomeId.equals(info.getHomeId()))
                    && (info.getKompileHome() == null || canonicalHome.toString().equals(info.getKompileHome()));
            if (sameHome) {
                live.add(info);
            }
        }
        return live;
    }

    /**
     * Lists live web/chat harness instances ({@code chat-harness}, {@code chat},
     * {@code kompile-app-chat-harness}, {@code kompile-app-chat}) concurrently sharing
     * {@code kompileHome}, deduplicated by {@code pid:port} so launcher + self-registration
     * entries for the same server never double-count. More than one entry indicates
     * duplicate web instances operating on the same Kompile home folder.
     */
    public static List<InstanceInfo> listLiveWebInstances(Path kompileHome) throws IOException {
        Map<String, InstanceInfo> dedup = new LinkedHashMap<>();
        for (InstanceInfo info : listLive(kompileHome)) {
            if (info.getType() != null && WEB_HARNESS_TYPES.contains(info.getType())) {
                String key = info.getPid() + ":" + info.getPort();
                dedup.putIfAbsent(key, info);
            }
        }
        return new ArrayList<>(dedup.values());
    }

    /**
     * Finds an instance by type.
     */
    public static InstanceInfo findByType(String type) throws IOException {
        for (InstanceInfo info : listAll()) {
            if (type.equals(info.getType())) {
                return info;
            }
        }
        return null;
    }

    /**
     * Finds all instances associated with a given project directory path.
     */
    public static List<InstanceInfo> findByProjectDir(String projectDir) throws IOException {
        List<InstanceInfo> result = new ArrayList<>();
        for (InstanceInfo info : listAll()) {
            if (projectDir.equals(info.getProjectDir())) {
                result.add(info);
            }
        }
        return result;
    }

    /**
     * Finds an instance by port.
     */
    public static InstanceInfo findByPort(int port) throws IOException {
        for (InstanceInfo info : listAll()) {
            if (info.getPort() == port) {
                return info;
            }
        }
        return null;
    }

    /**
     * Remove stale instance entries where the registered PID is dead AND the
     * port is no longer bound. This prevents stale ~/.kompile/instances/*.json
     * files from accumulating across restarts.
     *
     * @return the list of entries that were removed
     */
    public static List<InstanceInfo> gcDeadInstances() throws IOException {
        List<InstanceInfo> removed = new ArrayList<>();
        for (InstanceInfo info : listAll()) {
            boolean pidAlive = ProcessHandle.of(info.getPid())
                    .map(ProcessHandle::isAlive)
                    .orElse(false);
            if (!pidAlive && !isPortBound(info.getPort())) {
                unregister(info.getName());
                removed.add(info);
            }
        }
        return removed;
    }

    /**
     * Returns {@code true} when the loopback port is already bound (something
     * is listening on it), {@code false} when it is free.
     */
    static boolean isPortBound(int port) {
        try (java.net.ServerSocket s = new java.net.ServerSocket(port, 0,
                java.net.InetAddress.getLoopbackAddress())) {
            return false; // successfully bound — port is free
        } catch (IOException e) {
            return true; // could not bind — port is in use
        }
    }
}
