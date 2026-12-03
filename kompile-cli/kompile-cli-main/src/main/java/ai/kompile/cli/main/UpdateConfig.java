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
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */
package ai.kompile.cli.main;

import ai.kompile.cli.common.KompileHome;
import ai.kompile.cli.common.util.JsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Map;

/**
 * Persisted update preferences stored at {@code ~/.kompile/config/update.json}.
 * Uses {@link JsonNode}/{@link ObjectNode} directly so GraalVM native images need
 * no reflection metadata.
 */
public record UpdateConfig(UpdateChannel channel, boolean checkOnStartup, int checkIntervalHours) {

    public static final String ENV_CHANNEL = "KOMPILE_UPDATE_CHANNEL";
    public static final String ENV_CHANNEL_ALIAS = "KOMPILE_CHANNEL";
    public static final String ENV_NO_UPDATE_CHECK = "KOMPILE_NO_UPDATE_CHECK";
    public static final int DEFAULT_CHECK_INTERVAL_HOURS = 24;

    public enum ChannelSource {
        CLI("--channel"),
        ENVIRONMENT(ENV_CHANNEL),
        CONFIG("config"),
        DEFAULT("default");

        private final String label;

        ChannelSource(String label) {
            this.label = label;
        }

        public String label() {
            return label;
        }
    }

    public record ResolvedChannel(UpdateChannel channel, ChannelSource source) {
    }

    public UpdateConfig {
        checkIntervalHours = checkIntervalHours < 1 ? DEFAULT_CHECK_INTERVAL_HOURS : checkIntervalHours;
    }

    public static UpdateConfig defaults() {
        return new UpdateConfig(null, true, DEFAULT_CHECK_INTERVAL_HOURS);
    }

    public static Path defaultConfigPath() {
        return KompileHome.configDirectory().toPath().resolve("update.json");
    }

    public static UpdateConfig load() {
        return load(defaultConfigPath(), JsonUtils.standardMapper());
    }

    public static UpdateConfig load(Path configPath, ObjectMapper objectMapper) {
        if (configPath == null || !Files.isRegularFile(configPath)) {
            return defaults();
        }
        try {
            JsonNode root = objectMapper.readTree(configPath.toFile());
            if (root == null || !root.isObject()) {
                return defaults();
            }
            UpdateChannel channel = null;
            JsonNode channelNode = root.path("channel");
            if (channelNode.isTextual() && !channelNode.asText().isBlank()) {
                try {
                    channel = UpdateChannel.parse(channelNode.asText());
                } catch (IllegalArgumentException ignored) {
                    channel = null;
                }
            }
            boolean checkOnStartup = root.path("checkOnStartup").asBoolean(true);
            int intervalHours = root.path("checkIntervalHours").asInt(DEFAULT_CHECK_INTERVAL_HOURS);
            return new UpdateConfig(channel, checkOnStartup, intervalHours);
        } catch (IOException ignored) {
            return defaults();
        }
    }

    public static void save(Path configPath, UpdateConfig config, ObjectMapper objectMapper) throws IOException {
        Path parent = configPath.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        ObjectNode node = objectMapper.createObjectNode();
        if (config.channel() != null) {
            node.put("channel", config.channel().id());
        }
        node.put("checkOnStartup", config.checkOnStartup());
        node.put("checkIntervalHours", config.checkIntervalHours());

        Path temp = Files.createTempFile(parent != null ? parent : Path.of("."), "update-config-", ".tmp");
        try {
            objectMapper.writerWithDefaultPrettyPrinter().writeValue(temp.toFile(), node);
            try {
                Files.move(temp, configPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, configPath, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    public static ResolvedChannel resolveChannel(
            UpdateChannel cliOverride,
            Map<String, String> environment,
            UpdateConfig stored) {
        if (cliOverride != null) {
            return new ResolvedChannel(cliOverride, ChannelSource.CLI);
        }
        String envRaw = firstNonBlank(
                environment != null ? environment.get(ENV_CHANNEL) : null,
                environment != null ? environment.get(ENV_CHANNEL_ALIAS) : null);
        if (envRaw != null) {
            return new ResolvedChannel(UpdateChannel.parse(envRaw), ChannelSource.ENVIRONMENT);
        }
        if (stored != null && stored.channel() != null) {
            return new ResolvedChannel(stored.channel(), ChannelSource.CONFIG);
        }
        return new ResolvedChannel(UpdateChannel.DEFAULT, ChannelSource.DEFAULT);
    }

    public static boolean isStartupCheckEnabled(Map<String, String> environment, UpdateConfig stored) {
        if (environment != null) {
            if (isTruthy(environment.get(ENV_NO_UPDATE_CHECK))) {
                return false;
            }
            if (isTruthy(environment.get("CI"))) {
                return false;
            }
        }
        return stored == null || stored.checkOnStartup();
    }

    private static boolean isTruthy(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        String normalized = value.trim().toLowerCase(Locale.ROOT);
        return "1".equals(normalized) || "true".equals(normalized) || "yes".equals(normalized);
    }

    private static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first.trim();
        }
        if (second != null && !second.isBlank()) {
            return second.trim();
        }
        return null;
    }
}
