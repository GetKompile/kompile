package ai.kompile.cli.main.chat.config;

import ai.kompile.cli.main.chat.testing.TemporaryUserHome;
import ai.kompile.modelmanager.KompileModelManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TemporaryUserHome
class LocalModelThinkingTest {

    /** Qwen3's guard: thinking is on unless the caller passes enable_thinking=false. */
    private static final String QWEN3_TEMPLATE = """
            {%- for message in messages %}{{- '<|im_start|>' + message.role + '\\n' }}
            {%- if message.reasoning_content %}<think>{{ message.reasoning_content }}</think>{%- endif %}
            {%- endfor %}
            {%- if add_generation_prompt %}{{- '<|im_start|>assistant\\n' }}
            {%- if enable_thinking is defined and enable_thinking is false %}{{- '<think>\\n\\n</think>\\n\\n' }}{%- endif %}
            {%- endif %}""";

    @Test
    void qwen3StyleTemplateOffersOnOffWithThinkingOnByDefault() {
        LocalModelThinking.Controls controls = LocalModelThinking.parse(QWEN3_TEMPLATE);

        assertEquals("enable_thinking", controls.toggleArgument());
        assertEquals(List.of("enabled", "disabled"), controls.values());
        assertEquals("enabled", controls.defaultValue());
        assertEquals("Thinking off", controls.labels().get("disabled"));
        assertEquals(Map.of("enable_thinking", false), controls.templateArguments("disabled"));
        assertEquals(Map.of("enable_thinking", true), controls.templateArguments("enabled"));
        assertEquals(Map.of(), controls.templateArguments(""), "the model's own default sends nothing");
        assertEquals(Map.of(), controls.templateArguments("high"), "an undeclared level is never sent");
    }

    @Test
    void optInSwitchDefaultsToThinkingOff() {
        LocalModelThinking.Controls controls = LocalModelThinking.parse(
                "{%- if thinking is defined and thinking %}<think>{%- endif %}{{ messages[0].content }}");

        assertEquals("thinking", controls.toggleArgument());
        assertEquals("disabled", controls.defaultValue());
        assertEquals(Map.of("thinking", true), controls.templateArguments("enabled"));
    }

    @Test
    void gemma4OfficialTemplateDeclaresThinkingOffByDefault() {
        // Lines from the official Gemma 4 chat_template.jinja (kompile-e2e-tests resources).
        LocalModelThinking.Controls controls = LocalModelThinking.parse("""
                {%- set loop_messages = messages -%}
                {%- set enable_thinking = enable_thinking | default(false) -%}
                {%- set preserve_thinking = preserve_thinking | default(false) -%}
                {%- if enable_thinking or tools or (messages and messages[0]['role'] in ['system', 'developer']) -%}
                    {{- '<|turn>system\\n' -}}
                    {%- if enable_thinking -%}{{- '<|think|>\\n' -}}{%- endif -%}
                {%- endif -%}""");

        assertEquals("enable_thinking", controls.toggleArgument());
        assertEquals(List.of("enabled", "disabled"), controls.values());
        assertEquals("disabled", controls.defaultValue());
        assertEquals(Map.of("enable_thinking", true), controls.templateArguments("enabled"));
    }

    @Test
    void effortLevelsAreExactlyTheOnesTheTemplateCompares() {
        String template = """
                {%- set reasoning_effort = reasoning_effort | default("max") %}
                {%- if reasoning_effort == "low" %}Think briefly.{%- elif reasoning_effort == 'high' %}Think hard.{%- endif %}
                {%- if enable_thinking is defined and not enable_thinking %}<think></think>{%- endif %}""";

        LocalModelThinking.Controls controls = LocalModelThinking.parse(template);

        assertEquals("reasoning_effort", controls.effortArgument());
        assertEquals(List.of("low", "high", "max"), controls.efforts());
        assertEquals(List.of("disabled", "low", "high", "max"), controls.values());
        assertEquals("max", controls.defaultValue());
        assertEquals(Map.of("enable_thinking", true, "reasoning_effort", "high"),
                controls.templateArguments("high"));
        assertEquals(Map.of("enable_thinking", false), controls.templateArguments("disabled"));
    }

    @Test
    void membershipListsDeclareLevelsToo() {
        LocalModelThinking.Controls controls = LocalModelThinking.parse(
                "{%- if reasoning_effort is defined and reasoning_effort in ['low', \"medium\", 'high'] %}"
                        + "Reasoning: {{ reasoning_effort }}{%- endif %}");

        assertEquals(List.of("low", "medium", "high"), controls.values());
        assertEquals("", controls.defaultValue(), "no default is stated, so none is claimed");
        assertNull(controls.toggleArgument());
        assertEquals(Map.of("reasoning_effort", "medium"), controls.templateArguments("medium"));
    }

    @Test
    void aTemplateThatOnlyPrintsTheEffortOffersNothingItDoesNotDeclare() {
        LocalModelThinking.Controls controls = LocalModelThinking.parse(
                "{%- if not reasoning_effort is defined %}{%- set reasoning_effort = \"medium\" %}{%- endif %}"
                        + "Reasoning: {{ reasoning_effort }}");

        assertTrue(controls.values().isEmpty());
    }

    @Test
    void proseAndAttributeMentionsAreNotArguments() {
        LocalModelThinking.Controls controls = LocalModelThinking.parse(
                "Set enable_thinking is defined to think. {%- if message.thinking is defined %}"
                        + "{{ message.thinking }}{%- endif %}{{ message.reasoning_effort | default('low') }}");

        assertTrue(controls.values().isEmpty());
        assertTrue(LocalModelThinking.parse("").values().isEmpty());
        assertTrue(LocalModelThinking.parse(null).values().isEmpty());
    }

    @Test
    void readsTheTemplateFromEachFileTheEngineUsesInItsOrder(@TempDir Path dir) throws IOException {
        Path ggufOnly = Files.createDirectories(dir.resolve("gguf-only"));
        Path gguf = ggufOnly.resolve("Qwen3-0.6B-Q8_0.gguf");
        writeGguf(gguf, QWEN3_TEMPLATE);
        assertEquals("enable_thinking", LocalModelThinking.forLocation(gguf).toggleArgument());
        assertEquals(gguf, LocalModelThinking.templateSource(ggufOnly));

        // A staged artifact converted from a GGUF finds the source GGUF beside it.
        Path staged = ggufOnly.resolve("model.sdz");
        Files.writeString(staged, "not a real graph");
        assertEquals(List.of("enabled", "disabled"), LocalModelThinking.forLocation(staged).values());

        Path jinjaDir = Files.createDirectories(dir.resolve("jinja"));
        Files.writeString(jinjaDir.resolve("chat_template.jinja"),
                "{%- if thinking is defined and thinking %}<think>{%- endif %}");
        writeGguf(jinjaDir.resolve("model.gguf"), QWEN3_TEMPLATE);
        assertEquals("thinking", LocalModelThinking.forLocation(jinjaDir).toggleArgument(),
                "chat_template.jinja outranks the GGUF");

        Path configured = Files.createDirectories(dir.resolve("configured"));
        Files.writeString(configured.resolve("tokenizer_config.json"),
                "{\"chat_template\":[{\"name\":\"tool_use\",\"template\":\"x\"},"
                        + "{\"name\":\"default\",\"template\":\"{%- if reasoning_effort == 'low' or "
                        + "reasoning_effort == 'high' %}{%- endif %}{{ reasoning_effort | default('high') }}\"}]}");
        Files.writeString(configured.resolve("chat_template.jinja"), QWEN3_TEMPLATE);
        assertEquals(List.of("low", "high"), LocalModelThinking.forLocation(configured).values(),
                "tokenizer_config.json (named-list form, default entry) outranks chat_template.jinja");
        assertEquals("high", LocalModelThinking.forLocation(configured).defaultValue());

        Path withoutTemplate = Files.createDirectories(dir.resolve("config-without-template"));
        Files.writeString(withoutTemplate.resolve("tokenizer_config.json"), "{\"bos_token\":\"<s>\"}");
        Files.writeString(withoutTemplate.resolve("chat_template.jinja"), QWEN3_TEMPLATE);
        assertEquals("enable_thinking", LocalModelThinking.forLocation(withoutTemplate).toggleArgument(),
                "a tokenizer_config.json without a chat_template does not hide the jinja file");
    }

    @Test
    void anEditedTemplateIsReReadNotServedFromCache(@TempDir Path dir) throws IOException {
        Path jinja = dir.resolve("chat_template.jinja");
        Files.writeString(jinja, QWEN3_TEMPLATE);
        assertEquals("enabled", LocalModelThinking.forLocation(dir).defaultValue());

        Files.writeString(jinja, "{%- if enable_thinking is defined and enable_thinking %}<think>{%- endif %}");
        assertEquals("disabled", LocalModelThinking.forLocation(dir).defaultValue());
    }

    @Test
    void discoveryEntryFeedsTheThinkingPicker(@TempDir Path dir) throws IOException {
        Files.writeString(dir.resolve("chat_template.jinja"), QWEN3_TEMPLATE);
        String id = dir.toAbsolutePath().toString();
        KompileModelManager manager = new KompileModelManager(dir.resolve("cache"));

        LiveModelDiscovery.Model model = LocalModelThinking.liveModel(id, manager);

        assertEquals(List.of("enabled", "disabled"), model.variants());
        assertEquals("enabled", model.defaultVariant());
        assertEquals(LocalModelThinking.CAPABILITY_SOURCE, model.capabilitySource());
        ThinkingCapabilityProvider.ThinkingCapabilities capabilities = ChatProviderRegistry.find("kompile-local")
                .thinkingCapabilityProvider().resolve(model);
        assertTrue(capabilities.supported());
        assertEquals(List.of("enabled", "disabled"),
                capabilities.options().stream().map(ThinkingCapabilityProvider.Option::value).toList());
        assertEquals(Map.of("enable_thinking", false), LocalModelThinking.templateArguments(id, "disabled"));

        assertTrue(LocalModelThinking.liveModel("no-such-local-model", manager).variants().isEmpty());
        assertTrue(LocalModelThinking.liveModel("acme/not-cached", manager).variants().isEmpty(),
                "an uncached HuggingFace id is never downloaded to read its template");
    }

    @Test
    void templateDeclaresToolsDistinguishesExaoneFromToolCapableTemplates() {
        String exaone35 = "{% for message in messages %}{% if loop.first and message['role'] != 'system' %}"
                + "{{ '[|system|][|endofturn|]\\n' }}{% endif %}"
                + "{{ '[|' + message['role'] + '|]' + message['content'] }}"
                + "{% if message['role'] == 'user' %}{{ '\\n' }}{% else %}{{ '[|endofturn|]\\n' }}{% endif %}"
                + "{% endfor %}{% if add_generation_prompt %}{{ '[|assistant|]' }}{% endif %}";
        assertFalse(LocalModelThinking.templateDeclaresTools(exaone35),
                "EXAONE-3.5 plain instruct template declares no tools");
        assertTrue(LocalModelThinking.templateDeclaresTools(
                "{%- if enable_thinking or tools -%}{{ tools }}{%- endif -%}"),
                "Gemma-4 / tool-capable templates declare tools");
        assertTrue(LocalModelThinking.templateDeclaresTools(""),
                "missing/blank template fails open");
    }

    private static void writeGguf(Path file, String chatTemplate) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeLe(out, 0x46554747L, 4);
        writeLe(out, 3, 4);
        writeLe(out, 0, 8);
        writeLe(out, 2, 8);
        writeString(out, "general.architecture");
        writeLe(out, 8, 4);
        writeString(out, "qwen3");
        writeString(out, "tokenizer.chat_template");
        writeLe(out, 8, 4);
        writeString(out, chatTemplate);
        Files.write(file, out.toByteArray());
    }

    private static void writeString(ByteArrayOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        writeLe(out, bytes.length, 8);
        out.write(bytes);
    }

    private static void writeLe(ByteArrayOutputStream out, long value, int bytes) {
        for (int i = 0; i < bytes; i++) {
            out.write((int) ((value >>> (8 * i)) & 0xFF));
        }
    }
}
