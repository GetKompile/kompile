package ai.kompile.cli.main.graal;

import ai.kompile.cli.common.agent.acp.AcpProtocol;
import ai.kompile.cli.common.blob.BlobStoreConfig;
import ai.kompile.cli.main.chat.SessionModelLadder;
import ai.kompile.cli.main.chat.acp.AcpCommand;
import ai.kompile.cli.main.coordination.CoordinationMessage;
import ai.kompile.cli.main.coordination.OwedReply;
import ai.kompile.cli.main.sources.HarnessSourceConfig;
import ai.kompile.cli.main.sources.SourcesCommand;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KompileJacksonReflectionFeatureTest {

    @Test
    void identifiesJacksonConfigClassesRecordsAndNestedDtos() {
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(HarnessSourceConfig.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(HarnessSourceConfig.SourceEntry.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(SourcesCommand.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(BlobStoreConfig.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(BlobStoreConfig.ServeConfig.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(BlobStoreConfig.StoreEntry.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(CoordinationMessage.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(OwedReply.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(SessionModelLadder.ModelRung.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(AcpCommand.class));
        assertTrue(KompileJacksonReflectionFeature.shouldRegister(AcpProtocol.ImplementationInfo.class));
        assertFalse(KompileJacksonReflectionFeature.shouldRegister(KompileJacksonReflectionFeature.class));
    }

    @Test
    void staticReflectConfigIncludesSourcesAndCoordinationDtos() throws Exception {
        String resource = "/META-INF/native-image/ai.kompile/kompile-cli/reflect-config.json";
        try (InputStream input = getClass().getResourceAsStream(resource)) {
            assertNotNull(input, "missing native-image reflection configuration");
            JsonNode config = new ObjectMapper().readTree(input);
            Set<String> registered = new HashSet<>();
            config.forEach(entry -> registered.add(entry.path("name").asText()));

            Set<String> required = Set.of(
                    "ai.kompile.cli.main.sources.HarnessSourceConfig",
                    "ai.kompile.cli.main.sources.HarnessSourceConfig$SourceEntry",
                    "ai.kompile.cli.main.sources.SourcesCommand",
                    "ai.kompile.cli.common.blob.BlobStoreConfig",
                    "ai.kompile.cli.common.blob.BlobStoreConfig$ServeConfig",
                    "ai.kompile.cli.common.blob.BlobStoreConfig$StoreEntry",
                    "ai.kompile.cli.main.coordination.CoordinationMessage",
                    "ai.kompile.cli.main.coordination.OwedReply",
                    "ai.kompile.cli.main.chat.acp.AcpCommand",
                    "ai.kompile.cli.main.chat.acp.AcpCommandRegistrar",
                    "ai.kompile.cli.main.chat.config.AcpChatProvider");
            Set<String> missing = new HashSet<>(required);
            missing.removeAll(registered);
            assertTrue(missing.isEmpty(), "Missing from reflect-config.json: " + missing);
        }
    }
}
