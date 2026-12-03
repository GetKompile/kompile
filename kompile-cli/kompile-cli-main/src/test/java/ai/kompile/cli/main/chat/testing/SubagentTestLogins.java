package ai.kompile.cli.main.chat.testing;

import ai.kompile.cli.main.auth.CredentialStore;
import ai.kompile.cli.main.chat.SessionModelLadder.ModelRung;
import ai.kompile.cli.main.chat.config.SubagentRoutes;

import java.io.IOException;

/**
 * A subagent never borrows the parent chat's login, so a test that runs a native child gives it
 * its own: a stored API key named by the default subagent route. Use under {@link TemporaryUserHome}.
 */
public final class SubagentTestLogins {
    public static final String NAME = "subagent-fixture";
    public static final String KEY = "subagent-fixture-key";

    private SubagentTestLogins() { }

    /** Stores {@link #KEY} for {@code provider} and names it in the default subagent route. */
    public static void install(String provider) throws IOException {
        CredentialStore.create().putApiKey(provider, NAME, KEY, false);
        SubagentRoutes.none().withDefault(new ModelRung(null, null, NAME, null, null, null))
                .save(SubagentRoutes.path());
    }
}
