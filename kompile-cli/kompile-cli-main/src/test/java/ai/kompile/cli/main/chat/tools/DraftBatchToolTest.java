package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.main.chat.permission.PermissionService;
import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.cli.main.coordination.CoordinationStateManager;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** draft_batch over a real project directory and draft repository. */
@TemporaryUserHome
@ResourceLock(Resources.SYSTEM_PROPERTIES)
class DraftBatchToolTest {

    private final ObjectMapper om = new ObjectMapper();

    @TempDir Path project;

    private ToolContext context;
    private CoordinationStateManager coordinator;
    private DraftTool draft;
    private DraftBatchTool batch;

    @BeforeEach
    void setUp() throws Exception {
        Files.createDirectories(project.resolve(".git"));
        PermissionService permissions = new PermissionService();
        permissions.setAutoApproveAll(true);
        context = new ToolContext("draft-batch-session-" + System.nanoTime(), null, permissions, project,
                new ToolRegistry(om));
        coordinator = new CoordinationStateManager(project, "draft-batch-coordinator", om);
        draft = new DraftTool(coordinator);
        batch = new DraftBatchTool(coordinator);
    }

    @AfterEach
    void tearDown() {
        coordinator.shutdown();
    }

    private ToolResult runBatch(String json) throws Exception {
        JsonNode params = om.readTree(json);
        return batch.execute(params, context);
    }

    private String createDraft(String file, String from, String to) throws Exception {
        Files.writeString(project.resolve(file), from + "\n");
        ToolResult created = draft.execute(om.readTree("""
                {"action":"create","title":"%s","model":"sonnet",
                 "edits":[{"file_path":"%s","old_string":"%s","new_string":"%s"}]}"""
                .formatted(file, file, from, to)), context);
        assertFalse(created.isError(), created.getOutput());
        return String.valueOf(created.getMetadata().get("draft_id"));
    }

    @Test
    void appliesSeveralDraftsAndReadsThemInOneCallWithInheritedModel() throws Exception {
        String first = createDraft("a.txt", "alpha", "ALPHA");
        String second = createDraft("b.txt", "beta", "BETA");

        ToolResult result = runBatch("""
                {"model":"opus","agent_name":"lead","operations":[
                  {"action":"show","draft_id":"%s"},
                  {"action":"log","draft_id":"%s"},
                  {"action":"apply","draft_id":"%s"},
                  {"action":"apply","draft_id":"%s"},
                  {"action":"list","status":"all"},
                  {"action":"audit"}]}""".formatted(first, second, first, second));

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().startsWith("6/6 operations succeeded"), result.getOutput());
        assertTrue(result.getOutput().contains("+ALPHA"), "show section carries the diff");
        assertEquals("ALPHA\n", Files.readString(project.resolve("a.txt")));
        assertEquals("BETA\n", Files.readString(project.resolve("b.txt")));
        assertTrue(result.getOutput().contains("lead / opus"), "applies inherit the batch model and agent");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> results = (List<Map<String, Object>>) result.getMetadata().get("results");
        assertEquals(6, results.size());
        assertEquals("ok", results.get(2).get("status"));
        assertTrue(results.get(2).containsKey("apply_id"), "per-operation metadata is passed through");
    }

    @Test
    void failingOperationDoesNotBlockTheRest() throws Exception {
        String good = createDraft("a.txt", "alpha", "ALPHA");

        ToolResult result = runBatch("""
                {"model":"opus","operations":[
                  {"action":"apply","draft_id":"no-such-draft"},
                  {"action":"apply","draft_id":"%s"}]}""".formatted(good));

        assertFalse(result.isError(), result.getOutput());
        assertTrue(result.getOutput().startsWith("1/2 operations succeeded, 1 failed"), result.getOutput());
        assertTrue(result.getOutput().contains("[1] apply draft_id=no-such-draft — ERROR"), result.getOutput());
        assertEquals("ALPHA\n", Files.readString(project.resolve("a.txt")));
    }

    @Test
    void stopOnErrorSkipsTheRemainingOperations() throws Exception {
        String good = createDraft("a.txt", "alpha", "ALPHA");

        ToolResult result = runBatch("""
                {"model":"opus","stop_on_error":true,"operations":[
                  {"action":"apply","draft_id":"no-such-draft"},
                  {"action":"apply","draft_id":"%s"}]}""".formatted(good));

        assertTrue(result.isError(), "nothing succeeded");
        assertTrue(result.getOutput().startsWith("0/2 operations succeeded, 1 failed, 1 skipped"), result.getOutput());
        assertTrue(result.getOutput().contains("SKIPPED"), result.getOutput());
        assertEquals("alpha\n", Files.readString(project.resolve("a.txt")), "skipped apply wrote nothing");
    }

    @Test
    void mutatingOperationsStillRequireAModel() throws Exception {
        Files.writeString(project.resolve("a.txt"), "a\n");
        ToolResult result = runBatch("""
                {"operations":[{"action":"create","title":"t",
                  "edits":[{"file_path":"a.txt","old_string":"a","new_string":"b"}]},
                  {"action":"list"}]}""");

        assertFalse(result.isError(), "the read-only list still succeeds");
        assertTrue(result.getOutput().contains("model is required"), result.getOutput());
        assertTrue(result.getOutput().startsWith("1/2 operations succeeded, 1 failed"), result.getOutput());
    }

    @Test
    void rejectsEmptyAndOversizedBatches() throws Exception {
        assertTrue(runBatch("{\"operations\":[]}").isError());
        StringBuilder ops = new StringBuilder();
        for (int i = 0; i <= DraftBatchTool.MAX_OPERATIONS; i++) {
            ops.append(i == 0 ? "" : ",").append("{\"action\":\"list\"}");
        }
        ToolResult tooMany = runBatch("{\"operations\":[" + ops + "]}");
        assertTrue(tooMany.isError());
        assertTrue(tooMany.getOutput().contains("split into several draft_batch calls"), tooMany.getOutput());
    }

    @Test
    void entrySchemaMirrorsTheDraftToolSchema() {
        JsonNode itemProps = batch.parameterSchema().path("properties").path("operations")
                .path("items").path("properties");
        draft.parameterSchema().path("properties").fieldNames()
                .forEachRemaining(name -> assertTrue(itemProps.has(name), "operations[] lacks " + name));
    }
}
