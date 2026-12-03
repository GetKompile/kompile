/*
 * Copyright 2026 Kompile Inc.
 * Licensed under the Apache License, Version 2.0.
 */
package ai.kompile.cli.main.chat;

import ai.kompile.cli.main.chat.PolicyEnforceManager.Auditor;
import ai.kompile.cli.main.chat.PolicyEnforceManager.ScopeConfig;
import ai.kompile.cli.main.chat.ReminderManager.Scope;
import ai.kompile.cli.main.chat.config.LiveModelDiscovery;
import ai.kompile.cli.main.chat.config.ModelRouteCatalog;
import org.jline.reader.EndOfFileException;
import org.jline.reader.LineReader;
import org.jline.reader.UserInterruptException;

import java.io.IOException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * The interactive {@code /policy-enforce} editor: policy items, trigger, and the auditor's
 * {@code task} arguments (agent type or role, model, thinking, provider, auth route, workflow
 * purpose). Models come from {@link ModelRouteCatalog}, the discovery behind
 * {@code resolve_model}, so only routes a dispatched task can reach are offered. Changes to
 * both scopes are staged until Save; Cancel, Esc or EOF writes nothing.
 */
public final class PolicyEnforceWizard {

    static final String TITLE = "Policy enforcement";
    static final int MAX_LISTED_MODELS = 40;

    private final LineReader reader;
    private final PolicyEnforceManager manager;
    private final ModelRouteCatalog catalog;
    private final List<String> agentTypes;
    private final List<String> roles;
    private final BiConsumer<String, List<String>> page;
    private final Map<Scope, ScopeConfig> drafts = new EnumMap<>(Scope.class);
    private final Set<Scope> dirty = EnumSet.noneOf(Scope.class);
    private Scope scope;
    private String notice = "Changes are staged until Save. Esc cancels.";

    private PolicyEnforceWizard(LineReader reader, PolicyEnforceManager manager, ModelRouteCatalog catalog,
                                List<String> agentTypes, List<String> roles, Scope scope,
                                BiConsumer<String, List<String>> page) throws IOException {
        this.reader = reader;
        this.manager = manager;
        this.catalog = catalog;
        this.agentTypes = List.copyOf(agentTypes);
        this.roles = List.copyOf(roles);
        this.page = page;
        this.scope = scope;
        for (Scope each : Scope.values()) drafts.put(each, manager.scopeConfig(each));
    }

    /**
     * Runs the editor; returns what was saved (and, for Save and audit, the run result), or
     * null when cancelled.
     */
    public static String run(LineReader reader, PolicyEnforceManager manager, ModelRouteCatalog catalog,
                             List<String> agentTypes, List<String> roles, Scope scope,
                             BiConsumer<String, List<String>> page, Runnable closePage) throws IOException {
        try {
            return new PolicyEnforceWizard(reader, manager, catalog, agentTypes, roles, scope, page).loop();
        } catch (UserInterruptException | EndOfFileException cancelled) {
            return null;
        } finally {
            closePage.run();
        }
    }

    private String loop() throws IOException {
        while (true) {
            page.accept(TITLE, overview());
            String choice = read("Choice: ");
            try {
                switch (choice) {
                    case "0" -> { return null; }
                    case "1" -> addItem();
                    case "2" -> removeItem();
                    case "3" -> setTrigger();
                    case "4" -> chooseSubagent();
                    case "5" -> chooseRoute();
                    case "6" -> setPurpose();
                    case "7" -> {
                        Auditor base = editableAuditor();
                        update(draft().items(), draft().every(), new Auditor(base.agentType(), base.role(),
                                null, null, null, null, base.purpose()));
                    }
                    case "8" -> update(draft().items(), draft().every(), null);
                    case "9" -> {
                        scope = scope == Scope.SESSION ? Scope.PROJECT : Scope.SESSION;
                        notice = "Editing " + scope.displayName() + " scope.";
                    }
                    case "10" -> { return save(); }
                    case "11" -> {
                        if (!manager.isLive()) throw new IllegalArgumentException("Audits run only inside a live chat.");
                        String saved = save();
                        return saved + "\n" + manager.runNow();
                    }
                    default -> throw new IllegalArgumentException("Choose 0 through 11.");
                }
            } catch (IllegalArgumentException e) {
                notice = e.getMessage();
            }
        }
    }

    private List<String> overview() {
        ScopeConfig draft = draft();
        List<String> lines = new ArrayList<>();
        lines.add("Editing " + scope.displayName() + " scope"
                + (dirty.isEmpty() ? "" : " · unsaved changes in " + describeDirty()));
        lines.add("");
        if (draft.items().isEmpty()) {
            lines.add("Items: none in this scope" + (otherItems() > 0 ? " (" + otherItems() + " in the other scope)"
                    : " · nothing is audited until one exists"));
        } else {
            lines.add("Items (" + draft.items().size() + "):");
            for (int i = 0; i < draft.items().size(); i++) lines.add("  " + (i + 1) + ". " + draft.items().get(i));
        }
        lines.add("Trigger: " + (draft.every() != null ? describeTrigger(draft.every())
                : "inherited · " + describeTrigger(inheritedEvery())));
        lines.add("Auditor: task " + (draft.auditor() != null ? draft.auditor().describe()
                : "inherited · " + inheritedAuditor().describe()));
        lines.add("");
        lines.add("1. Add a policy item              2. Remove a policy item");
        lines.add("3. Set the trigger                4. Choose the auditor subagent or role");
        lines.add("5. Choose the auditor model       6. Set the workflow purpose");
        lines.add("7. Clear the model route          8. Inherit the auditor (reset)");
        lines.add("9. Switch to " + (scope == Scope.SESSION ? Scope.PROJECT : Scope.SESSION).displayName() + " scope");
        lines.add("10. Save and close                11. Save and audit now");
        lines.add("0. Cancel");
        lines.add(notice);
        return lines;
    }

    private void addItem() {
        String item = read("Policy item (what the agent must keep doing or never do): ");
        if (item.isEmpty()) throw new IllegalArgumentException("Item text cannot be blank.");
        if (draft().items().stream().anyMatch(item::equalsIgnoreCase)) {
            throw new IllegalArgumentException("That item is already in the " + scope.displayName() + " scope.");
        }
        List<String> items = new ArrayList<>(draft().items());
        items.add(item);
        update(items, draft().every(), draft().auditor());
    }

    private void removeItem() {
        List<String> items = new ArrayList<>(draft().items());
        if (items.isEmpty()) throw new IllegalArgumentException("No " + scope.displayName() + " items to remove.");
        int number = number(read("Item number to remove: "), items.size());
        items.remove(number - 1);
        update(items, draft().every(), draft().auditor());
    }

    private void setTrigger() {
        String value = read("Trigger: turns (10), a /loop duration (30m, 1h, 2h30m; minimum "
                + BoundedLoopManager.formatDurationMs(PolicyEnforceManager.MIN_INTERVAL_MS)
                + "), off, or blank to inherit: ");
        if (value.isEmpty()) {
            update(draft().items(), null, draft().auditor());
            return;
        }
        if (PolicyEnforceManager.Trigger.parse(value) == null) {
            throw new IllegalArgumentException(PolicyEnforceManager.invalidTrigger(value));
        }
        update(draft().items(), PolicyEnforceManager.Trigger.normalize(value), draft().auditor());
    }

    private void chooseSubagent() {
        List<String> options = new ArrayList<>(agentTypes);
        roles.forEach(role -> options.add("role:" + role));
        if (options.isEmpty()) throw new IllegalArgumentException("No subagent types or roles are registered.");
        String picked = pick("Auditor subagent", List.of("Current: " + editableAuditor().describe(),
                        "Agent types run with their built-in tools; roles apply the role's prompt and tool policy.", ""),
                options, option -> option.equals(PolicyEnforceManager.DEFAULT_AUDITOR) ? option + " (default)" : option,
                Function.identity(), options.size(), "Subagent (number or name): ");
        if (picked == null) return;
        Auditor base = editableAuditor();
        boolean role = picked.startsWith("role:");
        update(draft().items(), draft().every(), new Auditor(role ? null : picked,
                role ? picked.substring("role:".length()) : null, base.model(), base.thinking(),
                base.provider(), base.authenticationMethod(), base.purpose()));
    }

    /** Provider, then auth route, then a filtered model, then thinking: the resolve_model path. */
    private void chooseRoute() {
        List<ModelRouteCatalog.ProviderRoute> providers = catalog.providers();
        ModelRouteCatalog.ProviderRoute provider = pick("Auditor model · provider",
                List.of("Registered providers; registration is not proof of a valid login.", ""),
                providers, p -> p.id() + " — " + p.label() + " · " + p.authenticationMethod()
                        + (p.configured() ? " · this chat's provider" : "") + (p.localOnly() ? " · local" : ""),
                ModelRouteCatalog.ProviderRoute::id, providers.size(), "Provider (number or id): ");
        if (provider == null) return;

        String auth = "";
        if (!provider.authenticationMethods().isEmpty()) {
            List<String> methods = new ArrayList<>();
            methods.add("");
            methods.addAll(provider.authenticationMethods());
            auth = pick("Auditor model · " + provider.id() + " auth route",
                    List.of(provider.login(), "These are separate credentials; nothing falls back to another one.", ""),
                    methods, m -> m.isEmpty() ? "Provider default (" + provider.authenticationMethod() + ")" : m,
                    Function.identity(), methods.size(), "Auth route: ");
            if (auth == null) return;
        }

        String query = read("Filter " + provider.id() + " model ids (blank lists all): ");
        ModelRouteCatalog.Models models;
        try {
            models = catalog.models(provider.id(), auth, query);
        } catch (ModelRouteCatalog.DiscoveryException e) {
            throw new IllegalArgumentException(e.getMessage());
        }
        List<LiveModelDiscovery.Model> found = models.models();
        if (found.isEmpty()) {
            throw new IllegalArgumentException("No " + provider.id() + " model id contains '" + query + "' ("
                    + models.catalogSize() + " in the catalog).");
        }
        List<String> header = new ArrayList<>(List.of(models.login() + " · auth " + models.describeAuthentication(), ""));
        if (found.size() > MAX_LISTED_MODELS) {
            header.add((found.size() - MAX_LISTED_MODELS) + " more not shown; type an exact id or go back and filter.");
        }
        LiveModelDiscovery.Model model = pick("Auditor model · " + provider.id(), header, found,
                PolicyEnforceWizard::describeModel, LiveModelDiscovery.Model::id, MAX_LISTED_MODELS,
                "Model (number or id): ");
        if (model == null) return;

        String thinking = "";
        if (!model.thinkingVariants().isEmpty()) {
            List<LiveModelDiscovery.Variant> variants = new ArrayList<>();
            variants.add(new LiveModelDiscovery.Variant("", "Inherit (the route's default"
                    + (model.defaultVariant().isEmpty() ? "" : ", " + model.defaultVariant()) + ")"));
            variants.addAll(model.thinkingVariants());
            LiveModelDiscovery.Variant variant = pick("Auditor model · " + model.id() + " thinking", List.of(), variants,
                    v -> v.label().equals(v.value()) || v.value().isEmpty() ? v.label() : v.value() + " — " + v.label(),
                    LiveModelDiscovery.Variant::value, variants.size(), "Thinking: ");
            if (variant == null) return;
            thinking = variant.value();
        }

        Auditor base = editableAuditor();
        Auditor next = new Auditor(base.agentType(), base.role(), model.id(), thinking, provider.id(),
                models.authenticationMethod(), base.purpose());
        String invalid = next.validate();
        if (invalid != null) throw new IllegalArgumentException(invalid);
        update(draft().items(), draft().every(), next);
    }

    private void setPurpose() {
        String purpose = read("Workflow purpose (applies only while a workflow team is active; blank clears): ");
        Auditor base = editableAuditor();
        Auditor next = new Auditor(base.agentType(), base.role(), base.model(), base.thinking(), base.provider(),
                base.authenticationMethod(), purpose);
        String invalid = next.validate();
        if (invalid != null) throw new IllegalArgumentException(invalid);
        update(draft().items(), draft().every(), next);
    }

    private String save() throws IOException {
        List<String> messages = new ArrayList<>();
        for (Scope each : List.of(Scope.PROJECT, Scope.SESSION)) {
            if (dirty.contains(each)) messages.add(manager.saveScope(each, drafts.get(each)));
        }
        dirty.clear();
        return messages.isEmpty() ? "Policy enforcement unchanged; nothing to save." : String.join("\n", messages);
    }

    // ------------------------------------------------------------------------

    private ScopeConfig draft() {
        return drafts.get(scope);
    }

    private void update(List<String> items, String every, Auditor auditor) {
        drafts.put(scope, new ScopeConfig(items, every, auditor));
        dirty.add(scope);
        notice = "Unsaved changes; choose 10 to save or 0 to cancel.";
    }

    /** What an auditor edit starts from: this scope's own auditor, else the one in effect. */
    private Auditor editableAuditor() {
        return draft().auditor() != null ? draft().auditor() : inheritedAuditor();
    }

    private Auditor inheritedAuditor() {
        Auditor project = drafts.get(Scope.PROJECT).auditor();
        return scope == Scope.SESSION && project != null ? project : Auditor.DEFAULT;
    }

    private String inheritedEvery() {
        return scope == Scope.SESSION ? drafts.get(Scope.PROJECT).every() : null;
    }

    private int otherItems() {
        return drafts.get(scope == Scope.SESSION ? Scope.PROJECT : Scope.SESSION).items().size();
    }

    private String describeDirty() {
        return dirty.size() == 2 ? "both scopes" : dirty.iterator().next().displayName() + " scope";
    }

    private static String describeTrigger(String every) {
        PolicyEnforceManager.Trigger trigger = every == null ? null : PolicyEnforceManager.Trigger.parse(every);
        return trigger == null ? "off" : trigger.describe();
    }

    private static String describeModel(LiveModelDiscovery.Model model) {
        StringBuilder out = new StringBuilder(model.id());
        if (!model.variants().isEmpty()) out.append(" · thinking ").append(String.join("/", model.variants()));
        if (model.contextWindow() > 0) out.append(" · ").append(model.contextWindow() / 1000).append("k context");
        return out.toString();
    }

    /**
     * Shows up to {@code shown} options and reads a number or an exact id (matched against all
     * options); 0 or blank goes back and returns null.
     */
    private <T> T pick(String title, List<String> header, List<T> options, Function<T, String> label,
                       Function<T, String> id, int shown, String prompt) {
        List<String> lines = new ArrayList<>(header);
        for (int i = 0; i < Math.min(shown, options.size()); i++) {
            lines.add((i + 1) + ". " + label.apply(options.get(i)));
        }
        lines.add("0. Back");
        page.accept(title, lines);
        String answer = read(prompt);
        if (answer.isEmpty() || answer.equals("0")) return null;
        if (answer.matches("[0-9]+")) return options.get(number(answer, Math.min(shown, options.size())) - 1);
        for (T option : options) {
            if (id.apply(option).equalsIgnoreCase(answer)) return option;
        }
        throw new IllegalArgumentException("'" + answer + "' is not one of the listed choices.");
    }

    private static int number(String text, int max) {
        try {
            int number = Integer.parseInt(text.strip());
            if (number >= 1 && number <= max) return number;
        } catch (NumberFormatException ignored) {
            // reported below
        }
        throw new IllegalArgumentException("Choose a number from 1 through " + max + ".");
    }

    private String read(String prompt) {
        String value = reader.readLine(prompt);
        if (value == null) throw new EndOfFileException();
        return value.strip();
    }
}
