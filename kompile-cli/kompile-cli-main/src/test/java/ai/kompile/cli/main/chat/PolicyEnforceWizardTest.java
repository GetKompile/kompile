/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.config.ChatConfig;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelRouteCatalog;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PolicyEnforceWizardTest {

    private static final ReminderManager.Scope SESSION = ReminderManager.Scope.SESSION;
    private static final ReminderManager.Scope PROJECT = ReminderManager.Scope.PROJECT;

    @TempDir
    Path dir;

    private final List<ChatConfig> routes = new ArrayList<>();
    private final List<List<String>> pages = new ArrayList<>();

    private PolicyEnforceManager manager() {
        return PolicyEnforceManager.builder(new ObjectMapper(), "wizard-session",
                dir.resolve("session.policies.json"), dir.resolve("project/chat-policies.json"),
                dir.resolve("session.policy-enforce.json"), dir.resolve("project/chat-policy-enforce.json")).build();
    }

    private ModelRouteCatalog catalog(Function<ChatConfig, ModelDiscovery.Result> discovery) {
        return new ModelRouteCatalog(() -> null, route -> {
            routes.add(route);
            return discovery.apply(route);
        });
    }

    private ModelRouteCatalog sonnetCatalog() {
        return catalog(route -> ModelDiscovery.Result.success(List.of(
                new LiveModelDiscovery.Model("claude-sonnet-4-5", List.of("low", "high")),
                new LiveModelDiscovery.Model("claude-haiku-4-5", List.of())), List.of()));
    }

    private String run(PolicyEnforceManager manager, ModelRouteCatalog catalog, String... input) throws Exception {
        return PolicyEnforceWizard.run(reader(input), manager, catalog, List.of("code-reviewer", "explore-deep"),
                List.of("auditor"), SESSION, (title, lines) -> pages.add(lines), () -> { });
    }

    @Test
    void theWizardSetsItemsTriggerAndEveryAuditorTaskArgument() throws Exception {
        PolicyEnforceManager manager = manager();
        String result = run(manager, sonnetCatalog(),
                "1", "Plan before editing",
                "3", "every 5",
                "5", "anthropic", "oauth", "sonnet", "1", "high",
                "4", "explore-deep",
                "6", "review",
                "10");

        assertTrue(result.startsWith("Saved session policy enforcement: 1 policy item, trigger every 5 turns"), result);
        assertEquals("anthropic", routes.get(0).getProvider());
        assertEquals("oauth", routes.get(0).getAuthenticationMethod(), "models were listed on the chosen auth route");
        assertEquals(Map.of("agent_type", "explore-deep", "model", "claude-sonnet-4-5", "thinking", "high",
                        "provider", "anthropic", "authentication_method", "oauth", "purpose", "review"),
                manager.effectiveAuditor().taskArguments());
        assertEquals(List.of("Plan before editing"), manager.scopeConfig(SESSION).items());
        assertTrue(manager.scopeConfig(PROJECT).items().isEmpty(), "only the edited scope is written");
    }

    @Test
    void choosingARoleKeepsTheModelRouteAndClearingTheRouteKeepsTheRole() throws Exception {
        PolicyEnforceManager manager = manager();
        run(manager, sonnetCatalog(), "5", "anthropic", "1", "", "2", "4", "role:auditor", "10");
        // The provider-default route is stored as the method it resolved to, as resolve_model's taskArguments do.
        var expected = new java.util.LinkedHashMap<String, String>(Map.of("role", "auditor",
                "model", "claude-haiku-4-5", "provider", "anthropic"));
        String resolved = routes.get(0).getAuthenticationMethod();
        if (resolved != null) expected.put("authentication_method", resolved);
        assertEquals(expected, manager.effectiveAuditor().taskArguments());

        run(manager, sonnetCatalog(), "7", "10");
        assertEquals(Map.of("role", "auditor"), manager.effectiveAuditor().taskArguments());

        run(manager, sonnetCatalog(), "8", "10");
        assertEquals(PolicyEnforceManager.Auditor.DEFAULT, manager.effectiveAuditor());
    }

    @Test
    void cancelOrInterruptSavesNothing() throws Exception {
        PolicyEnforceManager manager = manager();
        assertNull(run(manager, sonnetCatalog(), "1", "Plan before editing", "3", "10", "0"));
        assertNull(run(manager, sonnetCatalog(), "1", "Plan before editing")); // input ends: Esc
        assertTrue(manager.scopeConfig(SESSION).items().isEmpty());
        assertNull(manager.scopeConfig(SESSION).every());
    }

    @Test
    void aDiscoveryFailureIsShownAndChangesNothing() throws Exception {
        PolicyEnforceManager manager = manager();
        ModelRouteCatalog failing = catalog(route -> ModelDiscovery.Result.failure(
                ModelDiscovery.Status.AUTH_REQUIRED, "Claude login required", List.of()));
        run(manager, failing, "5", "anthropic", "oauth", "", "10");
        assertTrue(pages.stream().anyMatch(lines -> lines.stream().anyMatch(line ->
                line.contains("AUTH_REQUIRED: Claude login required"))), pages.toString());
        assertEquals(1, routes.size(), "no other route or account is tried");
        assertEquals(PolicyEnforceManager.Auditor.DEFAULT, manager.effectiveAuditor());
    }

    @Test
    void invalidChoicesAreExplainedInPlace() throws Exception {
        PolicyEnforceManager manager = manager();
        run(manager, sonnetCatalog(), "3", "10s", "2", "4", "nobody", "11", "0");
        List<String> notices = pages.stream().map(lines -> lines.get(lines.size() - 1)).toList();
        assertTrue(notices.stream().anyMatch(n -> n.startsWith("Invalid trigger: '10s'")), notices.toString());
        assertTrue(notices.stream().anyMatch(n -> n.equals("No session items to remove.")), notices.toString());
        assertTrue(notices.stream().anyMatch(n -> n.equals("'nobody' is not one of the listed choices.")), notices.toString());
        assertTrue(notices.stream().anyMatch(n -> n.equals("Audits run only inside a live chat.")), notices.toString());
    }

    @Test
    void bothScopesAreEditedAndSavedTogether() throws Exception {
        PolicyEnforceManager manager = manager();
        String result = run(manager, sonnetCatalog(), "9", "1", "Never run git reset", "3", "30m",
                "9", "1", "Plan before editing", "10");
        assertTrue(result.contains("Saved project-global policy enforcement: 1 policy item, trigger every 30m"), result);
        assertTrue(result.contains("Saved session policy enforcement: 1 policy item"), result);
        assertEquals(List.of("Never run git reset"), manager.scopeConfig(PROJECT).items());
        assertEquals("30m", manager.scopeConfig(PROJECT).every());
        assertEquals(List.of("Plan before editing"), manager.scopeConfig(SESSION).items());
    }

    private static LineReader reader(String... lines) {
        var input = new ArrayDeque<>(List.of(lines));
        return (LineReader) Proxy.newProxyInstance(LineReader.class.getClassLoader(), new Class<?>[]{LineReader.class}, (p, method, args) -> {
            if (method.getName().equals("readLine")) {
                if (input.isEmpty()) throw new UserInterruptException("");
                return input.remove();
            }
            throw new UnsupportedOperationException(method.getName());
        });
    }
}
