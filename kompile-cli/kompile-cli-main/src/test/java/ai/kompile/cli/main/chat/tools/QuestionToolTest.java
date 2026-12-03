package ai.kompile.cli.main.chat.tools;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Answer routing and option matching for {@link QuestionTool}; execute() needs a console and is covered by wiring. */
class QuestionToolTest {

    private final QuestionTool tool = new QuestionTool();

    private final List<QuestionTool.Option> options = List.of(
            new QuestionTool.Option("Add the tool", "implement the question tool"),
            new QuestionTool.Option("Defer", "postpone until later"),
            new QuestionTool.Option("Ask again", ""));

    @Test
    void numericIndexSelectsOption() {
        String result = tool.describeAnswer("1", options, false);
        assertEquals("User answered: Add the tool", result);
    }

    @Test
    void caseInsensitiveLabelSelectsOption() {
        String result = tool.describeAnswer("defer.", options, false);
        assertEquals("User answered: Defer", result);
    }

    @Test
    void uniquePrefixSelectsOption() {
        String result = tool.describeAnswer("ask", options, false);
        assertEquals("User answered: Ask again", result);
    }

    @Test
    void ambiguousPrefixStaysCustom() {
        String result = tool.describeAnswer("a", options, false);
        assertTrue(result.startsWith("User answered (may include custom text): a"));
        assertTrue(result.contains("Raw input: a"));
    }

    @Test
    void customTextIsReturnedVerbatim() {
        String result = tool.describeAnswer("Ship it behind a flag", options, false);
        assertTrue(result.contains("Ship it behind a flag"));
        assertTrue(result.contains("Raw input: Ship it behind a flag"));
    }

    @Test
    void multipleSelectionsSplitOnCommas() {
        String result = tool.describeAnswer("1, Defer, 3", options, true);
        assertTrue(result.startsWith("User answered: "));
        assertTrue(result.contains("Add the tool"));
        assertTrue(result.contains("Defer"));
        assertTrue(result.contains("Ask again"));
    }

    @Test
    void emptyAnswerIsASkip() {
        assertTrue(tool.describeAnswer("   ", options, false)
                .startsWith("User answered with an empty line"));
    }

    @Test
    void freeTextQuestionReturnsRawAnswer() {
        assertEquals("User answered: somewhere else",
                tool.describeAnswer("somewhere else", List.of(), false));
    }

    @Test
    void pendingQueueRoutesAndConsumesAnswer() {
        CompletableFuture<String> pending = new CompletableFuture<>();
        assertTrue(QuestionTool.pendingQuestions().add(pending));
        assertTrue(QuestionTool.hasPendingQuestion());
        assertTrue(QuestionTool.submitAnswer("the answer"));
        assertEquals("the answer", pending.getNow(null));
        assertFalse(QuestionTool.hasPendingQuestion());
        assertFalse(QuestionTool.submitAnswer("second"));
    }

    @Test
    void cancelUnblocksWithoutAnswer() {
        CompletableFuture<String> pending = new CompletableFuture<>();
        assertTrue(QuestionTool.pendingQuestions().add(pending));
        QuestionTool.cancelPendingQuestions();
        assertTrue(pending.isDone());
        assertNull(pending.getNow("not-answered"));
        assertFalse(QuestionTool.hasPendingQuestion());
    }
}
