/*
 *   Copyright 2025 Kompile Inc.
 *
 *   Licensed under the Apache License, Version 2.0 (the "License");
 *   you may not use this file except in compliance with the License.
 *   You may obtain a copy of the License at
 *
 *       http://www.apache.org/licenses/LICENSE-2.0
 *
 *   Unless required by applicable law or agreed to in writing, software
 *   distributed under the License is distributed on an "AS IS" BASIS,
 *   WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *   See the License for the specific language governing permissions and
 *   limitations under the License.
 */

package ai.kompile.cli.main.chat.config;

import java.util.Locale;

/**
 * The standard-chat route a vendor agent name maps to: the provider client the normal
 * chat already runs that vendor through ({@link DirectLlmClient#resolveRoute}). One table
 * for every caller — chat titles for passthrough sessions and subagent delegation.
 */
public final class VendorAgentRoutes {

    /**
     * @param provider             the chat provider id
     * @param authenticationMethod the auth route, or {@code null} for the provider default
     * @param sameCliAndLogin      the route drives the SAME vendor binary on the SAME login the
     *                             vendor agent uses (claude, opencode, agy). Only those routes
     *                             can replace the vendor agent transparently; the others reach
     *                             the vendor through a different program or credential.
     */
    public record Route(String provider, String authenticationMethod, boolean sameCliAndLogin) {

        /** {@code base} switched onto this route as a standard (non-passthrough) chat config. */
        public ChatConfig applyTo(ChatConfig base) {
            ChatConfig route = base.copy();
            route.setChatMode("standard");
            route.setPassthroughManaged(false);
            route.setProvider(provider);
            if (authenticationMethod != null) route.setAuthenticationMethod(authenticationMethod);
            return route;
        }
    }

    private VendorAgentRoutes() {
    }

    /** The route for a vendor agent name, or {@code null} when it has no standard-chat client. */
    public static Route forAgent(String agent) {
        return switch (agent == null ? "" : agent.trim().toLowerCase(Locale.ROOT)) {
            case "claude" -> new Route("anthropic", "native", true);
            case "opencode" -> new Route("opencode", null, true);
            case "agy", "antigravity" -> new Route("gemini", "native", true);
            // The gemini vendor's OAuth chat route is the agy CLI, not the gemini CLI.
            case "gemini" -> new Route("gemini", "native", false);
            // Codex chat runs the Responses API on Kompile's OpenAI ChatGPT login, not the codex CLI's.
            case "codex" -> new Route("openai", "oauth", false);
            default -> null;
        };
    }

    /** The route a vendor agent runs on exactly like a normal chat agent, or {@code null}. */
    public static Route sameLoginRoute(String agent) {
        Route route = forAgent(agent);
        return route != null && route.sameCliAndLogin() ? route : null;
    }
}
