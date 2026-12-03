package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Vendor agents map to the provider client the normal chat already runs them through; only
 * the same-binary, same-login routes replace the vendor agent for subagent delegation.
 */
class VendorAgentRoutesTest {

    @Test
    void sameLoginRoutesAreTheNormalChatClientsForTheSameCli() {
        assertRoute("claude", "anthropic", "native");
        assertRoute("opencode", "opencode", null);
        assertRoute("agy", "gemini", "native");
        assertRoute("Antigravity", "gemini", "native");
    }

    @Test
    void routesThroughADifferentProgramOrLoginAreNotSubstitutes() {
        // gemini's chat route is the agy CLI; codex's chat route is Kompile's openai-codex login.
        assertNotNull(VendorAgentRoutes.forAgent("gemini"));
        assertNull(VendorAgentRoutes.sameLoginRoute("gemini"));
        assertNotNull(VendorAgentRoutes.forAgent("codex"));
        assertNull(VendorAgentRoutes.sameLoginRoute("codex"));
        // No standard-chat client at all.
        assertNull(VendorAgentRoutes.forAgent("qwen"));
        assertNull(VendorAgentRoutes.forAgent("pi"));
        assertNull(VendorAgentRoutes.forAgent(null));
    }

    @Test
    void appliedRouteIsAStandardConfigEvenFromAPassthroughParent() {
        ChatConfig passthrough = new ChatConfig();
        passthrough.setChatMode("passthrough");
        ChatConfig route = VendorAgentRoutes.forAgent("claude").applyTo(passthrough);
        assertEquals("standard", route.getChatMode());
        assertFalse(route.isPassthroughManaged());
        assertTrue(route.isClaudeCliNative());
        assertTrue(route.isValid(), "the claude CLI owns its login and default model");
    }

    @Test
    void anExplicitProviderOnAPassthroughParentSelectsAStandardRoute() {
        ChatConfig passthrough = new ChatConfig();
        passthrough.setChatMode("passthrough");
        ChatConfig child = SubagentChatConfig.configure(passthrough, "anthropic", null, null, "native");
        assertEquals("standard", child.getChatMode());
        assertTrue(child.isClaudeCliNative());
        assertTrue(child.isValid());
    }

    @Test
    void aProviderSwitchWithoutAModelDoesNotInheritTheParentsModel() {
        ChatConfig parent = new ChatConfig("openai", null, "gpt-5.6", null);
        ChatConfig child = SubagentChatConfig.configure(parent, "anthropic", null, null, "native");
        assertEquals("anthropic", child.getProvider());
        assertNull(child.getModel(), "a model id of another provider must not ride the new route");

        ChatConfig pinned = SubagentChatConfig.configure(parent, "anthropic", "sonnet", null, "native");
        assertEquals("sonnet", pinned.getModel());
        // Same provider, no model: the parent's model stays.
        assertEquals("gpt-5.6", SubagentChatConfig.configure(parent, null, null, null, null).getModel());
    }

    private static void assertRoute(String agent, String provider, String auth) {
        VendorAgentRoutes.Route route = VendorAgentRoutes.sameLoginRoute(agent);
        assertNotNull(route, agent);
        assertEquals(provider, route.provider(), agent);
        assertEquals(auth, route.authenticationMethod(), agent);
        assertTrue(route.sameCliAndLogin(), agent);
    }
}
