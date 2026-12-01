package ai.kompile.cli.main.chat.tools;

import ai.kompile.cli.common.util.JsonUtils;
import ai.kompile.cli.main.coordination.ResourceBudget;
import ai.kompile.cli.main.coordination.ResourceWeights;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;

class ResourcePolicyTest {
    @TempDir Path root;

    static ObjectNode smallTestPolicy() throws Exception {
        return (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"high","unknownShellClass":"high","rules":[
                  {"id":"small-test","tool":"bash","class":"low","all":[
                    {"path":"/shell/executable","op":"eq","value":"mvn"},
                    {"path":"/shell/argv","op":"contains","value":"test"},
                    {"path":"/shell/options/-Dtest","op":"eq","value":"SmallTest"}
                  ]}
                ]}
                """);
    }

    @Test void parsesExecutableFlagsAndQuotedValuesWithoutSubstringMatching() throws Exception {
        var policy = smallTestPolicy();
        assertFalse(decide(policy, "/home/agibsonccc/dev-apps/mvn/bin/mvn test -Dtest='SmallTest'").high());
        assertTrue(decide(policy, "mvn test -Dtest=SmallTestExtra").high());
        assertTrue(decide(policy, "printf 'mvn test -Dtest=SmallTest'").high());
        assertTrue(decide(policy, "mvn package -Dtest=SmallTest").high());
        assertFalse(decide(policy, "MAVEN_OPTS='-Xmx256m' mvn test -Dtest=SmallTest").high());
        assertFalse(decide(policy, "env MAVEN_OPTS='-Xmx256m' mvn test -Dtest=SmallTest").high());
    }

    @Test void chainsUseHighestCostAndComplexSyntaxUsesFallback() throws Exception {
        var policy = smallTestPolicy();
        assertFalse(decide(policy, "mvn test -Dtest=SmallTest && mvn test -Dtest=SmallTest").high());
        assertTrue(decide(policy, "mvn test -Dtest=SmallTest && mvn package").high());
        assertTrue(decide(policy, "mvn test -Dtest=SmallTest | other").high());
        for (String command : new String[]{"mvn test -Dtest=$TEST", "bash -c 'mvn test -Dtest=SmallTest'",
                "env -u FOO mvn test -Dtest=SmallTest", "mvn test -Dtest='SmallTest", "mvn test >out"}) {
            assertTrue(decide(policy, command).high(), command);
        }
    }

    @Test void typedArgumentsAndRulePriority() throws Exception {
        var policy = (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"high","unknownShellClass":"high","rules":[
                  {"id":"bounded","tool":"local_code_index","class":"low","all":[
                    {"path":"/arguments/action","op":"eq","value":"index"},
                    {"path":"/arguments/background","op":"eq","value":false},
                    {"path":"/arguments/wait_seconds","op":"lte","value":10}
                  ]},
                  {"id":"other","tool":"local_code_index","class":"high","all":[]}
                ]}
                """);
        var args = JsonUtils.standardMapper().createObjectNode().put("action", "index")
                .put("background", false).put("wait_seconds", 5);
        assertFalse(ResourcePolicy.classify(policy, "local_code_index", args).high());
        args.put("background", "false");
        assertTrue(ResourcePolicy.classify(policy, "local_code_index", args).high());
        args.put("background", false).put("wait_seconds", 11);
        assertTrue(ResourcePolicy.classify(policy, "local_code_index", args).high());
    }

    @Test void slashSetPreviewAndInvalidConfigDoNotOverwrite() throws Exception {
        assertTrue(ResourcePolicy.command(root, "set " + smallTestPolicy()).contains("saved"));
        assertTrue(ResourcePolicy.command(root, "preview bash {\"command\":\"mvn test -Dtest=SmallTest\"}")
                .contains("resourceClass=low"));
        assertTrue(ResourcePolicy.command(root, "set {\"rules\":[]}").contains("error"));
        assertEquals(smallTestPolicy(), ResourcePolicy.load(root));
        assertTrue(ResourcePolicy.command(root, "rules").contains("small-test"));
    }

    @Test void editsRulesAndDefaultsAndPreservesArgumentTypes() throws Exception {
        assertTrue(ResourcePolicy.command(root, "default low").contains("saved"));
        assertTrue(ResourcePolicy.command(root, "unknown-shell low").contains("saved"));
        assertTrue(ResourcePolicy.command(root, "add " + smallTestPolicy().path("rules").get(0)).contains("saved"));
        assertTrue(ResourcePolicy.command(root, "add " + smallTestPolicy().path("rules").get(0)).contains("error"));
        assertTrue(ResourcePolicy.command(root, "remove small-test").contains("saved"));
        assertEquals("low", ResourcePolicy.load(root).path("defaultClass").asText());
        assertTrue(ResourcePolicy.command(root, "preview process {\"action\":\"status\"}").contains("non-launch"));
    }

    @Test void flagPairsAndUnsupportedSyntaxDoNotAccidentallyMatch() throws Exception {
        var policy = smallTestPolicy();
        var rule = (ObjectNode) policy.path("rules").get(0);
        ((com.fasterxml.jackson.databind.node.ArrayNode) rule.path("all")).addObject()
                .put("path", "/shell/argv").put("op", "sequence")
                .set("value", JsonUtils.standardMapper().readTree("[\"-pl\",\"my-module\"]"));
        assertFalse(decide(policy, "mvn test -pl my-module -Dtest=SmallTest").high());
        assertTrue(decide(policy, "mvn test -pl other my-module -Dtest=SmallTest").high());
        assertTrue(decide(policy, "mvn test -pl my-module -- -Dtest=SmallTest").high());
        assertNull(ResourcePolicy.shell("mvn test &&"));
        assertEquals("a\\b", ResourcePolicy.shell("mvn \"a\\b\"").get(0).get(1));
    }

    @Test void admissionIsOffByDefaultAndOptInRestoresGuarding() throws Exception {
        var defaults = ResourcePolicy.defaults();
        for (String command : new String[]{"free -m", "df -h", "nvidia-smi", "uname -a",
                "printf 'status'", "ps -ef && date", "mvn test", "ninja", "python job.py",
                "./build.sh", "ssh host 'mvn test'", "bash -c 'free -m'"})
            assertFalse(decide(defaults, command).high(), command);
        var unmatchedTool = JsonUtils.standardMapper().createObjectNode().put("action", "train");
        assertFalse(ResourcePolicy.classify(defaults, "graph_embeddings", unmatchedTool).high());

        // Opt-in per command:
        assertTrue(ResourcePolicy.command(root, "rule builds high mvn").contains("saved"));
        assertTrue(decide(ResourcePolicy.load(root), "mvn test").high());
        assertFalse(decide(ResourcePolicy.load(root), "ssh host 'mvn test'").high());

        // Opt-in for everything unmatched:
        assertTrue(ResourcePolicy.command(root, "default high").contains("saved"));
        assertTrue(decide(ResourcePolicy.load(root), "ssh host 'mvn test'").high());
        assertTrue(ResourcePolicy.command(root, "unknown-shell high").contains("saved"));
        assertTrue(decide(ResourcePolicy.load(root), "bash -c 'free -m'").high());
    }

    @Test void plainTextRulesApplyToBothLaunchSurfacesAndCanBeRemoved() throws Exception {
        assertTrue(ResourcePolicy.command(root, "default high").contains("saved"));
        assertTrue(ResourcePolicy.command(root, "rule version low java -version").contains("saved"));
        assertTrue(ResourcePolicy.command(root, "check java -version").contains("resourceClass=low"));
        assertTrue(ResourcePolicy.command(root, "check java -jar app.jar").contains("resourceClass=high"));
        var args = JsonUtils.standardMapper().createObjectNode().put("action", "launch").put("command", "java -version");
        assertFalse(ResourcePolicy.classify(root, "process", args).high());
        assertTrue(ResourcePolicy.command(root, "rule version low java -version").contains("error"));
        assertTrue(ResourcePolicy.command(root, "remove version").contains("saved"));
        assertTrue(ResourcePolicy.classify(root, "process", args).high());
        assertTrue(ResourcePolicy.command(root, "help").contains("no JSON needed"));
        assertTrue(ResourcePolicy.command(root, "sources").contains("from built-in"));
    }

    @Test void sourcePrecedenceAndIndependentFieldInheritance() throws Exception {
        Path user = root.resolve("user.json"), project = root.resolve("project.json");
        java.nio.file.Files.writeString(user, "{\"defaultClass\":\"low\"}");
        java.nio.file.Files.writeString(project, "{\"unknownShellClass\":\"low\"}");
        var merged = ResourcePolicy.loadSources(user, project);
        assertEquals("low", merged.path("defaultClass").asText());
        assertEquals("low", merged.path("unknownShellClass").asText());
        assertEquals(ResourcePolicy.defaults().path("rules"), merged.path("rules"));
        java.nio.file.Files.writeString(project, "{\"defaultClass\":\"high\",\"rules\":[]}");
        merged = ResourcePolicy.loadSources(user, project);
        assertEquals("high", merged.path("defaultClass").asText());
        assertTrue(merged.path("rules").isEmpty());
        java.nio.file.Files.writeString(project, "{\"defautClass\":\"low\"}");
        assertThrows(IllegalArgumentException.class, () -> ResourcePolicy.loadSources(user, project));
    }

    @Test void scalarEditsDoNotFreezeDefaultsAndInheritRemovesOverrides() throws Exception {
        assertTrue(ResourcePolicy.command(root, "default low").contains("saved"));
        var stored = JsonUtils.standardMapper().readTree(root.resolve(".kompile/resource-policy.json").toFile());
        assertEquals(1, stored.size());
        assertFalse(stored.has("rules"));
        assertTrue(ResourcePolicy.command(root, "inherit default").contains("saved"));
        assertFalse(JsonUtils.standardMapper().readTree(root.resolve(".kompile/resource-policy.json").toFile()).has("defaultClass"));
    }

    @Test void malformedPolicyStillAllowsHelpAndExplicitRepair() throws Exception {
        java.nio.file.Files.createDirectories(root.resolve(".kompile"));
        java.nio.file.Files.writeString(root.resolve(".kompile/resource-policy.json"), "not json");
        assertTrue(ResourcePolicy.command(root, "help").contains("no JSON needed"));
        assertTrue(ResourcePolicy.command(root, "show").contains("error"));
        assertTrue(ResourcePolicy.command(root, "set " + smallTestPolicy()).contains("saved"));
    }

    @Test void globalChangesAreScopedAndProjectOverridesWin() throws Exception {
        Path user = root.resolve("user/resource-policy.json");
        assertTrue(ResourcePolicy.command(root, "global default low", user).contains("saved"));
        assertFalse(java.nio.file.Files.exists(root.resolve(".kompile/resource-policy.json")));
        assertTrue(ResourcePolicy.command(root, "check custom-job", user).contains("resourceClass=low"));
        assertTrue(ResourcePolicy.command(root, "default high", user).contains("saved"));
        assertTrue(ResourcePolicy.command(root, "check custom-job", user).contains("resourceClass=high"));
        assertTrue(ResourcePolicy.command(root, "global check custom-job", user).contains("resourceClass=low"));
        assertTrue(ResourcePolicy.command(root, "sources", user).contains("defaultClass: high (from project)"));
        assertTrue(ResourcePolicy.command(root, "inherit default", user).contains("saved"));
        assertTrue(ResourcePolicy.command(root, "check custom-job", user).contains("resourceClass=low"));
    }

    @Test void aShellRunningAScriptFileIsClassifiedAsThatScript() throws Exception {
        var policy = (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"low","unknownShellClass":"low","rules":[
                  {"id":"native-build","tool":"bash","class":"high","all":[
                    {"path":"/shell/executable","op":"eq","value":"native_build.sh"}
                  ]}
                ]}
                """);
        assertTrue(decide(policy, "bash tools/agent-workflow/native_build.sh cpu round-7").high());
        assertTrue(decide(policy, "WORKFLOW_LOG_ROOT=/var/logs bash tools/agent-workflow/native_build.sh cpu").high());
        assertTrue(decide(policy, "cd /srv/checkout && sh tools/agent-workflow/native_build.sh cuda").high());
        assertTrue(decide(policy, "tools/agent-workflow/native_build.sh cpu").high());
        assertFalse(decide(policy, "bash tools/agent-workflow/java_install.sh :nd4j-api").high());
        // The script's own arguments are the argv a rule sees.
        ((ObjectNode) policy.path("rules").get(0).path("all").get(0)).put("path", "/shell/argv")
                .put("op", "prefix").set("value", JsonUtils.standardMapper().readTree("[\"cuda\"]"));
        assertTrue(decide(policy, "bash native_build.sh cuda round-7").high());
        assertFalse(decide(policy, "bash native_build.sh cpu round-7").high());
        // An inline body is still opaque: it is not the script it names.
        policy.put("unknownShellClass", "high");
        assertTrue(decide(policy, "bash -c 'git status'").high());
        assertTrue(decide(policy, "bash").high());
    }

    @Test void weightedRuleInterpolatesArgvIntoLanes() throws Exception {
        var policy = (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"low","unknownShellClass":"high","rules":[
                  {"id":"build","tool":"bash","class":"weighted","lanes":["build:${argv[0]}"],"all":[
                    {"path":"/shell/executable","op":"eq","value":"native_build.sh"}
                  ]}
                ]}
                """);
        var decision = decide(policy, "bash tools/native_build.sh cuda t1");
        assertEquals("weighted", decision.resourceClass());
        assertTrue(decision.high());
        assertEquals(List.of("build:cuda"), decision.lanes());
    }

    @Test void highRuleWithoutLanesIsExclusive() throws Exception {
        var decision = decide(smallTestPolicy(), "mvn package");
        assertEquals("high", decision.resourceClass());
        assertTrue(decision.high());
        assertEquals(List.of("*"), decision.lanes());
    }

    @Test void lowDecisionHasNoLanes() throws Exception {
        var decision = decide(smallTestPolicy(), "mvn test -Dtest=SmallTest");
        assertEquals("low", decision.resourceClass());
        assertFalse(decision.high());
        assertEquals(List.of(), decision.lanes());
    }

    @Test void missingArgvTokenSkipsRule() throws Exception {
        var policy = (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"high","unknownShellClass":"high","rules":[
                  {"id":"short","tool":"bash","class":"weighted","lanes":["x:${argv[5]}"],"all":[
                    {"path":"/shell/executable","op":"eq","value":"native_build.sh"}
                  ]}
                ]}
                """);
        var decision = decide(policy, "bash tools/native_build.sh cuda t1");
        assertEquals("high", decision.resourceClass());
        assertTrue(decision.reason().startsWith("unmatched"));
        assertEquals(List.of("*"), decision.lanes());
    }

    @Test void validationRejectsBadLanes() throws Exception {
        var weightedWithoutLanes = JsonUtils.standardMapper().readTree("""
                {"defaultClass":"high","unknownShellClass":"high","rules":[
                  {"id":"w","tool":"bash","class":"weighted","all":[]}
                ]}
                """);
        var emptyLanes = JsonUtils.standardMapper().readTree("""
                {"defaultClass":"high","unknownShellClass":"high","rules":[
                  {"id":"e","tool":"bash","class":"high","lanes":[],"all":[]}
                ]}
                """);
        var lanesOnLow = JsonUtils.standardMapper().readTree("""
                {"defaultClass":"high","unknownShellClass":"high","rules":[
                  {"id":"l","tool":"bash","class":"low","lanes":["x"],"all":[]}
                ]}
                """);
        assertThrows(IllegalArgumentException.class, () -> ResourcePolicy.validate(weightedWithoutLanes));
        assertThrows(IllegalArgumentException.class, () -> ResourcePolicy.validate(emptyLanes));
        assertThrows(IllegalArgumentException.class, () -> ResourcePolicy.validate(lanesOnLow));
    }

    @Test void weightedRuleWithWeightsOnlyHoldsNoLane() throws Exception {
        var policy = (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"low","unknownShellClass":"high","rules":[
                  {"id":"gpu-batch","tool":"bash","class":"weighted",
                   "weights":{"cores":4,"ramGb":12,"gpu":{"memGb":12}},"all":[
                    {"path":"/shell/executable","op":"eq","value":"run_test_batch.sh"}
                  ]}
                ]}
                """);
        var decision = decide(policy, "bash tools/run_test_batch.sh cuda t1");
        assertTrue(decision.weighted());
        assertEquals(List.of(), decision.lanes());
        assertEquals(new ResourceWeights(4, 12, ResourceWeights.ANY_DEVICE, 12, false), decision.weights());
    }

    @Test void starToolRuleMatchesBashAndProcess() throws Exception {
        var policy = (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"low","unknownShellClass":"high","rules":[
                  {"id":"build","tool":"*","class":"weighted","lanes":["build:${argv[0]}"],"all":[
                    {"path":"/shell/executable","op":"eq","value":"native_build.sh"}
                  ]}
                ]}
                """);
        assertEquals(List.of("build:cpu"), decide(policy, "bash native_build.sh cpu").lanes());
        var process = ResourcePolicy.classify(policy, "process", JsonUtils.standardMapper().createObjectNode()
                .put("action", "launch").put("command", "bash native_build.sh cuda"));
        assertEquals(List.of("build:cuda"), process.lanes());
    }

    @Test void buildToolCommandsAreShellParsedLikeBash() throws Exception {
        var policy = (ObjectNode) JsonUtils.standardMapper().readTree("""
                {"defaultClass":"low","unknownShellClass":"high","rules":[
                  {"id":"mvn","tool":"*","class":"weighted","weights":{"cores":4,"ramGb":8},"all":[
                    {"path":"/shell/executable","op":"eq","value":"mvn"}
                  ]}
                ]}
                """);
        var mvn = JsonUtils.standardMapper().createObjectNode()
                .put("command", "/home/agibsonccc/dev-apps/mvn/bin/mvn -pl :module install").put("description", "d");
        var decision = ResourcePolicy.classify(policy, "build", mvn);
        assertEquals("weighted", decision.resourceClass(), decision.reason());
        assertEquals(new ResourceWeights(4, 8, null, 0, false), decision.weights());
        var gradle = JsonUtils.standardMapper().createObjectNode().put("command", "gradle build").put("description", "d");
        assertFalse(ResourcePolicy.classify(policy, "build", gradle).high());

        // A plain-text rule covers the build tool as well as bash and process, and removes from all three.
        assertTrue(ResourcePolicy.command(root, "rule builds high mvn").contains("saved"));
        assertTrue(ResourcePolicy.classify(root, "build", mvn).high());
        assertTrue(ResourcePolicy.command(root, "remove builds").contains("saved"));
        assertFalse(ResourcePolicy.classify(root, "build", mvn).high());
    }

    @Test void validationRejectsBadWeightsAndBudgets() throws Exception {
        for (String bad : List.of(
                // weights on a low rule
                "{\"defaultClass\":\"low\",\"unknownShellClass\":\"low\",\"rules\":[{\"id\":\"a\",\"tool\":\"bash\",\"class\":\"low\",\"weights\":{\"cores\":1},\"all\":[]}]}",
                // negative RAM
                "{\"defaultClass\":\"low\",\"unknownShellClass\":\"low\",\"rules\":[{\"id\":\"a\",\"tool\":\"bash\",\"class\":\"weighted\",\"weights\":{\"ramGb\":-1},\"all\":[]}]}",
                // gpu with neither memGb nor exclusive
                "{\"defaultClass\":\"low\",\"unknownShellClass\":\"low\",\"rules\":[{\"id\":\"a\",\"tool\":\"bash\",\"class\":\"weighted\",\"weights\":{\"gpu\":{\"device\":\"0\"}},\"all\":[]}]}",
                // unknown weights field
                "{\"defaultClass\":\"low\",\"unknownShellClass\":\"low\",\"rules\":[{\"id\":\"a\",\"tool\":\"bash\",\"class\":\"weighted\",\"weights\":{\"disk\":1},\"all\":[]}]}",
                // weighted as a fallback class
                "{\"defaultClass\":\"weighted\",\"unknownShellClass\":\"low\",\"rules\":[]}",
                // duplicate budget device
                "{\"defaultClass\":\"low\",\"unknownShellClass\":\"low\",\"rules\":[],\"budget\":{\"gpus\":[{\"device\":\"0\",\"memGb\":1},{\"device\":\"0\",\"memGb\":2}]}}")) {
            var node = JsonUtils.standardMapper().readTree(bad);
            assertThrows(IllegalArgumentException.class, () -> ResourcePolicy.validate(node), bad);
        }
    }

    @Test void projectBudgetMayLowerButNotRaiseTheUserBudget() throws Exception {
        Path user = root.resolve("user-policy.json");
        Path project = root.resolve("project-policy.json");
        Files.writeString(user, """
                {"budget":{"cores":28,"ramGb":96,"gpus":[{"device":"0","memGb":22},{"device":"1","memGb":7}]}}
                """);
        Files.writeString(project, """
                {"budget":{"cores":40,"ramGb":64,"gpus":[{"device":"0","memGb":10},{"device":"9","memGb":99}]}}
                """);
        var config = ResourcePolicy.loadSources(user, project);
        ResourceBudget budget = ResourcePolicy.resolveBudget(config.path("budget"),
                new ResourceBudget(1, 1, List.of()));
        assertEquals(28, budget.cores());
        assertEquals(64, budget.ramGb());
        assertEquals(List.of(new ResourceBudget.Gpu("0", 10), new ResourceBudget.Gpu("1", 7)), budget.gpus());
    }

    @Test void absentBudgetDimensionsComeFromTheHost() throws Exception {
        var explicit = JsonUtils.standardMapper().readTree("{\"ramGb\":48}");
        ResourceBudget host = new ResourceBudget(12, 80, List.of(new ResourceBudget.Gpu("0", 20)));
        ResourceBudget budget = ResourcePolicy.resolveBudget(explicit, host);
        assertEquals(12, budget.cores());
        assertEquals(48, budget.ramGb());
        assertEquals(host.gpus(), budget.gpus());
    }

    private ResourcePolicy.Decision decide(ObjectNode policy, String command) {
        return ResourcePolicy.classify(policy, "bash", JsonUtils.standardMapper().createObjectNode().put("command", command));
    }
}
