package ai.kompile.cli.main.chat.tools;

import ai.kompile.app.services.diffindex.DiffIndexEntry;
import ai.kompile.app.services.diffindex.DiffIndexService;
import ai.kompile.cli.main.chat.agent.AgentConfig;
import ai.kompile.cli.main.chat.drafts.DraftDiffIndexFeed;
import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import ai.kompile.cli.main.coordination.EditLockResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** End-to-end draft tool flow over a real project directory, draft repository and diff index. */
@TemporaryUserHome
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DraftToolTest {

    private final ObjectMapper om = new ObjectMapper();

    @TempDir Path project;

    private PermissionService permissions;
    private ToolContext context;
    private CoordinationStateManager coordinator;
    private DraftTool tool;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(project.resolve(".git"));
        permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        context = new ToolContext("draft-session-" + System.nanoTime(), null, permissions, project,
                new ToolRegistry(om));
        coordinator = new CoordinationStateManager(project, "draft-coordinator", om);
        tool = new DraftTool(coordinator);
    }

    @AfterEach
    void tearDown() {
        coordinator.shutdown();
    }

    private ToolResult run(ToolContext ctx, String json) throws Exception {
        JsonNode params = om.readTree(json);
        return tool.execute(params, ctx);
    }

    private ToolResult run(String json) throws Exception {
        return run(context, json);
    }

    private String draftIdOf(ToolResult result) {
        return String.valueOf(result.getMetadata().get("draft_id"));
    }

    @Test
    void mutatingActionsRequireAModel() throws Exception {
        Files.writeString(project.resolve("a.txt"), "a\n");
        ToolResult result = run("""
                {"action":"create","title":"t","edits":[{"file_path":"a.txt","old_string":"a","new_string":"b"}]}""");
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("model is required"));
        assertFalse(Files.exists(project.resolve(".kompile/drafts.git/refs/kompile")));
    }

    @Test
    void createReviseApplyRevertWithAgentModelAndDiffIndex() throws Exception {
        Files.writeString(project.resolve("a.txt"), "alpha\nbeta\n");
        ToolContext worker = new ToolContext(context.getSessionId(),
                AgentConfig.builder("worker-1").modelOverride("sonnet").build(), permissions, project,
                new ToolRegistry(om));

        ToolResult created = run(worker, """
                {"action":"create","title":"Rename beta","model":"something-else",
                 "edits":[{"file_path":"a.txt","old_string":"beta","new_string":"BETA"}]}""");
        assertFalse(created.isError(), created.getOutput());
        String draftId = draftIdOf(created);
        assertTrue(created.getOutput().contains("worker-1 / sonnet (agent-config)"), created.getOutput());
        assertEquals("alpha\nbeta\n", Files.readString(project.resolve("a.txt")), "drafting writes nothing");

        ToolResult revised = run("""
                {"action":"revise","draft_id":"%s","model":"opus","agent_name":"lead",
                 "patches":[{"file_path":"a.txt","patch":"@@\\n-alpha\\n+ALPHA\\n BETA"}],
                 "files":[{"file_path":"docs/new.md","content":"hello\\n"}]}""".formatted(draftId));
        assertFalse(revised.isError(), revised.getOutput());
        assertTrue(revised.getOutput().contains("lead / opus (self-reported)"), revised.getOutput());

        ToolResult shown = run("{\"action\":\"show\",\"draft_id\":\"" + draftId + "\"}");
        assertTrue(shown.getOutput().contains("+ALPHA"), shown.getOutput());
        assertTrue(shown.getOutput().contains("+++ b/docs/new.md"), shown.getOutput());

        ToolResult applied = run("{\"action\":\"apply\",\"draft_id\":\"" + draftId + "\",\"model\":\"opus\"}");
        assertFalse(applied.isError(), applied.getOutput());
        assertEquals("ALPHA\nBETA\n", Files.readString(project.resolve("a.txt")));
        assertEquals("hello\n", Files.readString(project.resolve("docs/new.md")));
        String applyId = String.valueOf(applied.getMetadata().get("apply_id"));

        ToolResult audit = run("{\"action\":\"audit\"}");
        assertTrue(audit.getOutput().contains(applyId + "  [applied]"), audit.getOutput());

        ToolResult reverted = run("{\"action\":\"revert\",\"apply_id\":\"" + applyId + "\",\"model\":\"opus\"}");
        assertFalse(reverted.isError(), reverted.getOutput());
        assertEquals("alpha\nbeta\n", Files.readString(project.resolve("a.txt")));
        assertFalse(Files.exists(project.resolve("docs/new.md")));

        DiffIndexService index = new DiffIndexService(project.resolve(DraftDiffIndexFeed.PROJECT_INDEX_DIR));
        index.init();
        List<DiffIndexEntry> entries = index.search(null, null, null, null, DraftDiffIndexFeed.SOURCE,
                null, null, 50, "timestamp", "asc");
        assertTrue(entries.stream().anyMatch(e -> "sonnet".equals(e.getModel())
                && DraftDiffIndexFeed.TYPE_REVISION.equals(e.getDiffType())), "revision by the configured model");
        assertTrue(entries.stream().anyMatch(e -> DraftDiffIndexFeed.TYPE_APPLY.equals(e.getDiffType())));
        assertTrue(entries.stream().anyMatch(e -> DraftDiffIndexFeed.TYPE_REVERT.equals(e.getDiffType())));
        assertTrue(entries.stream().allMatch(e -> draftId.equals(e.getDraftId())));
    }

    @Test
    void applyRefusesFilesLockedByAnotherAgent() throws Exception {
        Files.writeString(project.resolve("a.txt"), "a\n");
        ToolResult created = run("""
                {"action":"create","title":"t","model":"sonnet",
                 "edits":[{"file_path":"a.txt","old_string":"a","new_string":"b"}]}""");
        String draftId = draftIdOf(created);

        EditLockResult lock = coordinator.tryAcquireEditLock(project.resolve("a.txt").toString(), "modify", "builder");
        assertTrue(lock.isAcquired(), "precondition: another agent holds the file");

        ToolResult applied = run("""
                {"action":"apply","draft_id":"%s","model":"opus","agent_name":"lead"}""".formatted(draftId));
        assertTrue(applied.isError(), applied.getOutput());
        assertTrue(applied.getOutput().contains("locked by builder"), applied.getOutput());
        assertEquals("a\n", Files.readString(project.resolve("a.txt")));
    }

    @Test
    void draftsCannotCoverFilesOutsideTheProject() throws Exception {
        ObjectNode params = om.createObjectNode();
        params.put("action", "create");
        params.put("title", "t");
        params.put("model", "sonnet");
        params.putArray("files").addObject().put("file_path", project.resolveSibling("elsewhere.txt").toString())
                .put("content", "x");
        ToolResult result = tool.execute(params, context);
        assertTrue(result.isError());
        assertTrue(result.getOutput().contains("inside the project"), result.getOutput());
    }

    @Test
    void supersedeClosesAFoldedInDraftAndDropsItFromTheDefaultList() throws Exception {
        Files.writeString(project.resolve("Test.java"), "import old.Helper;\nclass Test {}\n");
        String earlierFix = draftIdOf(run("""
                {"action":"create","title":"earlier fix","model":"sonnet",
                 "edits":[{"file_path":"Test.java","old_string":"class Test {}","new_string":"class Test { int fix; }"}]}"""));
        String rewrite = draftIdOf(run("""
                {"action":"create","title":"shared-helper rewrite","model":"sonnet",
                 "edits":[{"file_path":"Test.java","old_string":"import old.Helper;","new_string":"import shared.Helper;"}]}"""));

        // Drafts cannot be stacked on an unapplied draft: r2 of the rewrite folds the fix in from HEAD.
        ToolResult revised = run("""
                {"action":"revise","draft_id":"%s","model":"sonnet","note":"folds in the earlier fix",
                 "edits":[{"file_path":"Test.java","old_string":"class Test {}","new_string":"class Test { int fix; }"}]}"""
                .formatted(rewrite));
        assertFalse(revised.isError(), revised.getOutput());

        ToolResult superseded = run("""
                {"action":"supersede","draft_id":"%s","supersede_with":"%s","model":"opus",
                 "note":"r2 of the rewrite already includes this fix"}""".formatted(earlierFix, rewrite));
        assertFalse(superseded.isError(), superseded.getOutput());
        assertEquals(rewrite, String.valueOf(superseded.getMetadata().get("superseded_by")));
        assertTrue(superseded.getOutput().contains("Superseded " + earlierFix + " at revision 2"), superseded.getOutput());
        assertTrue(superseded.getOutput().contains("by " + rewrite + " (r2"), superseded.getOutput());
        assertEquals("import old.Helper;\nclass Test {}\n", Files.readString(project.resolve("Test.java")),
                "superseding writes nothing");

        // The default list is the apply list: the superseded draft is gone, the replacement stays.
        ToolResult open = run("{\"action\":\"list\",\"model\":\"opus\"}");
        assertFalse(open.getOutput().contains(earlierFix), open.getOutput());
        assertTrue(open.getOutput().contains(rewrite), open.getOutput());
        assertEquals(1, open.getMetadata().get("count"));
        ToolResult all = run("{\"action\":\"list\",\"status\":\"all\",\"model\":\"opus\"}");
        assertTrue(all.getOutput().contains(earlierFix + "  [superseded]"), all.getOutput());
        assertTrue(all.getOutput().contains("superseded by: " + rewrite), all.getOutput());
        ToolResult onlySuperseded = run("{\"action\":\"list\",\"status\":\"superseded\",\"model\":\"opus\"}");
        assertTrue(onlySuperseded.getOutput().contains(earlierFix), onlySuperseded.getOutput());
        assertFalse(onlySuperseded.getOutput().contains(rewrite + "  ["), onlySuperseded.getOutput());

        ToolResult shown = run("{\"action\":\"show\",\"draft_id\":\"" + earlierFix + "\"}");
        assertTrue(shown.getOutput().contains("[superseded] r2"), shown.getOutput());
        assertTrue(shown.getOutput().contains("Superseded by: " + rewrite), shown.getOutput());
        ToolResult logged = run("{\"action\":\"log\",\"draft_id\":\"" + earlierFix + "\"}");
        assertTrue(logged.getOutput().contains("[superseded] by " + rewrite), logged.getOutput());
        assertTrue(logged.getOutput().contains("r2 of the rewrite already includes this fix"), logged.getOutput());

        // Applying the superseded draft is refused and points at the replacement; the replacement applies.
        ToolResult refused = run("""
                {"action":"apply","draft_id":"%s","model":"opus"}""".formatted(earlierFix));
        assertTrue(refused.isError(), refused.getOutput());
        assertTrue(refused.getOutput().contains("superseded by " + rewrite), refused.getOutput());
        assertEquals("import old.Helper;\nclass Test {}\n", Files.readString(project.resolve("Test.java")));

        ToolResult applied = run("""
                {"action":"apply","draft_id":"%s","model":"opus"}""".formatted(rewrite));
        assertFalse(applied.isError(), applied.getOutput());
        assertEquals("import shared.Helper;\nclass Test { int fix; }\n", Files.readString(project.resolve("Test.java")));
    }

    @Test
    void supersedeRefusesBadReplacementsAndRequiresAModel() throws Exception {
        Files.writeString(project.resolve("a.txt"), "a\n");
        String one = draftIdOf(run("""
                {"action":"create","title":"one","model":"sonnet","edits":[{"file_path":"a.txt","old_string":"a","new_string":"b"}]}"""));
        String two = draftIdOf(run("""
                {"action":"create","title":"two","model":"sonnet","edits":[{"file_path":"a.txt","old_string":"a","new_string":"c"}]}"""));

        ToolResult noModel = run("{\"action\":\"supersede\",\"draft_id\":\"" + one + "\",\"supersede_with\":\"" + two + "\"}");
        assertTrue(noModel.isError());
        assertTrue(noModel.getOutput().contains("model is required"), noModel.getOutput());

        ToolResult self = run("""
                {"action":"supersede","draft_id":"%s","supersede_with":"%s","model":"opus"}""".formatted(one, one));
        assertTrue(self.isError(), self.getOutput());
        assertTrue(self.getOutput().contains("cannot supersede itself"), self.getOutput());

        ToolResult missing = run("{\"action\":\"supersede\",\"draft_id\":\"" + one + "\",\"model\":\"opus\"}");
        assertTrue(missing.isError(), missing.getOutput());
        assertTrue(missing.getOutput().contains("supersede_with is required"), missing.getOutput());

        ToolResult unknown = run("""
                {"action":"supersede","draft_id":"%s","supersede_with":"nope","model":"opus"}""".formatted(one));
        assertTrue(unknown.isError(), unknown.getOutput());
        assertTrue(unknown.getOutput().contains("No draft named nope"), unknown.getOutput());

        // Every refusal commits nothing: the draft is still at r1 and still open.
        ToolResult shown = run("{\"action\":\"show\",\"draft_id\":\"" + one + "\"}");
        assertEquals(1, shown.getMetadata().get("revision"));
        assertTrue(shown.getOutput().contains("[open] r1"), shown.getOutput());
        assertFalse(shown.getOutput().contains("Superseded by"), shown.getOutput());
    }
}
