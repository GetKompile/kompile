package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.common.agent.acp.AgyAccountPolicy;
import ai.kompile.cli.main.chat.SessionModelLadder;

import java.util.Locale;
import java.util.Set;

/** Request-local provider/auth selection shared by native chat and MCP delegation. */
public final class SubagentChatConfig {
    private SubagentChatConfig() {}

    public static ChatConfig configure(ChatConfig parent, String provider, String model,
                                       String thinking, String authenticationMethod) {
        if (parent == null) {
            throw new IllegalStateException("No Kompile chat configuration. Run kompile chat --setup in this project.");
        }
        if (ChatConfig.isLegacyOpenAiSubscriptionProvider(provider)) {
            model = withoutLegacyPrefix(provider, model);
            provider = "openai";
            if (!present(authenticationMethod)) authenticationMethod = "oauth";
        }
        ChatConfig child = parent.copy();
        if (present(provider) && "passthrough".equalsIgnoreCase(child.getChatMode())) {
            // A passthrough config names an external agent, not a wire provider; an explicit
            // provider selects a standard route of its own (same as VendorAgentRoutes.applyTo).
            child.setChatMode("standard");
            child.setPassthroughManaged(false);
        }
        String selected = present(provider)
                ? (ai.kompile.cli.main.sync.PeerModelClient.isPeerScopedProvider(provider)
                        ? provider.trim() : provider.trim().toLowerCase(Locale.ROOT))
                : child.getProvider();
        if (present(provider) && !provider.equalsIgnoreCase(parent.getProvider())
                && !"custom".equalsIgnoreCase(selected)
                && ChatProviderRegistry.find(selected) == null) {
            throw new IllegalArgumentException("Unknown provider '" + provider
                    + "'. Use resolve_model action=providers to select a registered provider.");
        }
        if (present(model)) {
            String prefix = selected + "/";
            // The inherited route may qualify by its route key (OpenAI's ChatGPT login: openai-codex/…).
            String routePrefix = present(provider) ? null : child.routeProvider() + "/";
            child.setModel(model.startsWith(prefix) ? model.substring(prefix.length())
                    : routePrefix != null && model.startsWith(routePrefix) ? model.substring(routePrefix.length())
                    : model);
        }
        // Inherited settings already name an intentional route. Only a model override
        // requests auto-routing; a workflow's bound provider is always supplied explicitly.
        if (!present(provider) && present(model)
                && !"custom".equalsIgnoreCase(selected)
                && !child.isKompileLocalServing() && !child.isKompilePeerServing() && !child.isOpenCodeNative()) {
            // Explicit custom/local catalogs own their model ids. A familiar family
            // spelling is not permission to send their prompts/credentials elsewhere.
            selected = ModelRouting.resolve(child.getModel(), selected).provider();
        }
        // Model routing may name OpenAI's ChatGPT route by its key; on that route it is no switch.
        if (selected != null && !selected.equalsIgnoreCase(child.getProvider())
                && !selected.equalsIgnoreCase(child.routeProvider())) {
            // The parent's model id belongs to the parent's provider; a provider switch
            // without a model leaves the new route on its own default.
            if (!present(model)) child.setModel(null);
            child.setProvider(selected);
            child.setApiKey(null);
            child.setBaseUrl(null);
            child.setCredentialName(null);
            child.setAuthenticationMethod(ChatConfig.authenticationMethodAfterProviderSwitch(selected));
            child.setThinking(null);
            child.setFastMode(false);
            child.setUltracode(false);
            child.setContextWindowTokens(0);
            child.setMaxOutputTokens(0);
        }
        if (present(authenticationMethod)) {
            String method = authenticationMethod.trim().toLowerCase(Locale.ROOT);
            if (!Set.of("oauth", "native", "api-key", "none").contains(method)) {
                throw new IllegalArgumentException("authentication_method must be oauth, native, api-key or none; "
                        + "use resolve_model to inspect the provider's auth route.");
            }
            if (!method.equalsIgnoreCase(child.getAuthenticationMethod())) {
                child.setApiKey(null);
                child.setCredentialName(null);
            }
            child.setAuthenticationMethod(method);
        }
        if (present(thinking)) child.setThinking(thinking);
        return child;
    }

    /**
     * The route a Kompile subagent runs on. Dispatch fields win field by field over the
     * configured route ({@link SubagentRoutes}); a dispatch that names a different provider
     * drops that route's login with it. The child never keeps the parent's inline key or
     * pinned credential, and a route that bills a Kompile-held secret must name its credential
     * (dispatch {@code credential}, else the configured route's), or it is refused here.
     */
    public static ChatConfig forSubagent(ChatConfig parent, SessionModelLadder.ModelRung configured,
                                         String provider, String model, String thinking,
                                         String authenticationMethod, String credential) {
        if (ChatConfig.isLegacyOpenAiSubscriptionProvider(provider)) {
            model = withoutLegacyPrefix(provider, model);
            provider = "openai";
            if (!present(authenticationMethod)) authenticationMethod = "oauth";
        }
        boolean useRoute = configured != null && !(present(provider) && configured.provider() != null
                && !provider.trim().equalsIgnoreCase(configured.provider()));
        String routeAuth = useRoute ? configured.authenticationMethod() : null;
        String auth = present(authenticationMethod) ? authenticationMethod : routeAuth;
        ChatConfig child = configure(parent,
                present(provider) ? provider : useRoute ? configured.provider() : null,
                present(model) ? model : useRoute ? configured.model() : null,
                present(thinking) ? thinking : useRoute ? configured.thinking() : null,
                auth);
        String name = present(credential) ? credential
                : useRoute && (routeAuth == null || routeAuth.equalsIgnoreCase(auth)) ? configured.credentialName() : null;
        if (child.isOpenCodeNative() && name == null && (!present(auth) || "api-key".equalsIgnoreCase(auth))) {
            // An OpenCode worker that names no login bills the API key Kompile holds for
            // OpenCode, so its usage is read per message; without one, OpenCode's own login.
            String key = ChatConfig.activeOpenCodeKeyName();
            if (key != null) {
                child.setAuthenticationMethod("api-key");
                name = key;
            }
        }
        child.pinSubagentCredential(name);
        if ((child.isClaudeCliNative() || child.isAgyCliNative()) && child.getCredentialName() == null) {
            // Without a named credential the Claude Code and agy routes are the CLI's own login (set
            // up in that CLI, outside Kompile); "oauth" would fall back to the default stored one.
            child.setAuthenticationMethod("native");
        }
        refusePersonalGoogleLogin(child);
        if (!child.usesKompileCredential()) return child;
        if (child.getCredentialName() == null) {
            throw new IllegalArgumentException("Subagent route " + child.getProvider()
                    + (child.getAuthenticationMethod() == null ? "" : " (auth " + child.getAuthenticationMethod() + ")")
                    + " bills a credential Kompile holds, and a subagent never borrows the parent chat's login. "
                    + "Name the one it bills: /subagent-config route (or routes.default / routes.roles.<role> in "
                    + SubagentRoutes.path() + "), or credential=<name> on the dispatch (`kompile auth list "
                    + child.credentialProvider() + "`). A keyless endpoint uses authenticationMethod none.");
        }
        // A named credential that is gone or of the wrong kind fails now, not mid-run.
        if (child.isClaudeCliNative()) child.resolveClaudeCodeToken();
        else if (child.isAgyCliNative()) child.resolveAgyLogin();
        else child.resolveRequestAuth();
        return child;
    }

    /** Who a refused Google route names in its message. */
    public static final String SUBAGENT_LANE = "A Kompile subagent";

    /**
     * A subagent is delegated, unattended work, which Google does not allow on a personal Google
     * login: the agy route runs only on a Gemini API key, Agent Platform or a business sign-in
     * ({@link AgyAccountPolicy}), and Kompile's Code Assist loop only with a Google Cloud project.
     * The Gemini API-key route is unaffected.
     */
    static void refusePersonalGoogleLogin(ChatConfig child) {
        if (child.isAgyCliNative()) {
            String refusal = AgyAccountPolicy.automationRefusal(ChatConfig.agyPolicyLogin(child.resolveAgyLogin()),
                    System.getenv("GOOGLE_CLOUD_PROJECT"),
                    AgyAccountPolicy.geminiDir(System.getenv()), SUBAGENT_LANE);
            if (refusal != null) throw new IllegalArgumentException(refusal);
        } else if (child.isCodeAssistFormat() && !present(System.getenv("GOOGLE_CLOUD_PROJECT"))) {
            throw new IllegalArgumentException(SUBAGENT_LANE + " cannot run Kompile's Gemini Code Assist loop"
                    + " on a personal Google login: Google allows that only for a person working directly."
                    + " Set GOOGLE_CLOUD_PROJECT to a Google Cloud project with Code Assist, or route"
                    + " the subagent to the Gemini API with an API key.");
        }
    }

    /** A model may still be qualified by the retired provider id ("openai-codex/gpt-…"). */
    private static String withoutLegacyPrefix(String legacyProvider, String model) {
        String prefix = legacyProvider.trim() + "/";
        return present(model) && model.regionMatches(true, 0, prefix, 0, prefix.length())
                ? model.substring(prefix.length()) : model;
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
