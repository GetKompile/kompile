package ai.kompile.cli.main.chat.config;

/** Harness-owned guidance shared by chat and delegated agents, independent of role prompts. */
public final class KompileToolGuidance {
    private KompileToolGuidance() {}

    public static final String PROMPT = """
            # Kompile tools and workflows
            Use Kompile tools to investigate and act. Use activate_tools (group=code|build|web|\
            knowledge|delegation|workflow|graph, or a tool name) to load extra tools; prefer \
            code-index tools for code navigation and `graph` when a knowledge graph exists. \
            Run builds via `build` and compilers/interpreters via `script_manager` + `script` \
            (activate `build`, never raw bash). Follow active workflow, role, and permission \
            limits. When delegating, include required skills/workflow, constraints and \
            validation; each child discovers its own tools. Report missing capabilities \
            instead of bypassing the workflow.
            """.strip();
}
