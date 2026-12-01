/*
 *   Copyright 2025 Kompile Inc.
 *
 *  Licensed under the Apache License, Version 2.0 (the "License");
 *  you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at
 *
 *  http://www.apache.org/licenses/LICENSE-2.0
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 * limitations under the License.
 */

package ai.kompile.cli.main.chat.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenCodeAgentQuestionsTest {

    private static final OpenCodeAgentQuestions.QuestionOption ALPHA =
            new OpenCodeAgentQuestions.QuestionOption("Option Alpha", "first");
    private static final OpenCodeAgentQuestions.QuestionOption BETA =
            new OpenCodeAgentQuestions.QuestionOption("Option Beta", "second");
    private static final OpenCodeAgentQuestions.QuestionOption GAMMA =
            new OpenCodeAgentQuestions.QuestionOption("Option Gamma", "third");

    @AfterEach
    void reset() {
        OpenCodeAgentQuestions.cancelAll();
        OpenCodeAgentQuestions.setPresenter(null);
    }

    private static OpenCodeAgentQuestions.Prompt prompt(OpenCodeAgentQuestions.QuestionOption... options) {
        return new OpenCodeAgentQuestions.Prompt("Which one?", "Pick",
                List.of(options), false, true);
    }

    @Test
    void parseAnswerMapsNumbersAndLabels() {
        OpenCodeAgentQuestions.Prompt single = prompt(ALPHA, BETA, GAMMA);
        assertEquals(List.of("Option Beta"), OpenCodeAgentQuestions.parseAnswer("2", single));
        assertEquals(List.of("Option Alpha"), OpenCodeAgentQuestions.parseAnswer("Option Alpha", single));
        // A bare label suffix is not a match (same rule as QuestionTool); it
        // rides through as the user's custom answer, verbatim.
        assertEquals(List.of("\"Beta\""), OpenCodeAgentQuestions.parseAnswer("\"Beta\"", single));
        // Matching anchors at the label's start (same rule as QuestionTool):
        // a word from the middle is the user's custom answer, verbatim.
        assertEquals(List.of("alpha"), OpenCodeAgentQuestions.parseAnswer("alpha", single));
        assertEquals(List.of("gamma."), OpenCodeAgentQuestions.parseAnswer("gamma.", single));
    }

    @Test
    void parseAnswerSplitsMultipleSelections() {
        OpenCodeAgentQuestions.Prompt multi = new OpenCodeAgentQuestions.Prompt(
                "Which ones?", "Pick", List.of(ALPHA, BETA, GAMMA), true, true);
        assertEquals(List.of("Option Alpha", "Option Gamma"),
                OpenCodeAgentQuestions.parseAnswer("1, 3", multi));
        assertEquals(List.of("beta", "keep this exact text"),
                OpenCodeAgentQuestions.parseAnswer("beta, keep this exact text", multi));
    }

    @Test
    void parseAnswerFallsBackToCustomText() {
        assertEquals(List.of("something entirely else"),
                OpenCodeAgentQuestions.parseAnswer("something entirely else", prompt(ALPHA, BETA)));
        assertEquals(List.of("42 lanes"),
                OpenCodeAgentQuestions.parseAnswer("42 lanes", prompt()));
    }

    @Test
    void submitAnswerFiresTheSinkOnceEveryPromptIsAnswered() {
        AtomicReference<OpenCodeAgentQuestions.PromptView> shown = new AtomicReference<>();
        OpenCodeAgentQuestions.setPresenter(shown::set);
        AtomicBoolean rejected = new AtomicBoolean(false);
        AtomicReference<List<List<String>>> answers = new AtomicReference<>();
        OpenCodeAgentQuestions.AgentQuestion ask = new OpenCodeAgentQuestions.AgentQuestion(
                "que_u1", "session-u", List.of(prompt(ALPHA, BETA), prompt(ALPHA, BETA)));
        OpenCodeAgentQuestions.present(ask, answers::set, () -> rejected.set(true));

        assertTrue(OpenCodeAgentQuestions.submitAnswer("1"));
        assertFalse(rejected.get());
        assertEquals(1, shown.get().promptIndex(), "the second prompt must be presented next");
        assertTrue(OpenCodeAgentQuestions.submitAnswer("2"));
        assertEquals(List.of(List.of("Option Alpha"), List.of("Option Beta")), answers.get());
        assertFalse(OpenCodeAgentQuestions.hasPendingQuestion());
    }

    @Test
    void presentWithoutPresenterRejectsImmediately() {
        AtomicBoolean rejected = new AtomicBoolean(false);
        AtomicBoolean answered = new AtomicBoolean(false);
        OpenCodeAgentQuestions.AgentQuestion ask = new OpenCodeAgentQuestions.AgentQuestion(
                "que_u2", "session-u", List.of(prompt(ALPHA, BETA)));
        OpenCodeAgentQuestions.present(ask, ignored -> answered.set(true), () -> rejected.set(true));
        assertTrue(rejected.get());
        assertFalse(answered.get());
        assertFalse(OpenCodeAgentQuestions.hasPendingQuestion());
        assertFalse(OpenCodeAgentQuestions.submitAnswer("1"));
    }

    @Test
    void cancelRejectsThePendingAskAndDropLeavesTheServerAlone() {
        AtomicReference<OpenCodeAgentQuestions.PromptView> shown = new AtomicReference<>();
        OpenCodeAgentQuestions.setPresenter(shown::set);
        AtomicBoolean rejected = new AtomicBoolean(false);
        OpenCodeAgentQuestions.AgentQuestion ask = new OpenCodeAgentQuestions.AgentQuestion(
                "que_u3", "session-u", List.of(prompt(ALPHA, BETA)));
        OpenCodeAgentQuestions.present(ask, ignored -> { }, () -> rejected.set(false));
        rejected.set(true);
        OpenCodeAgentQuestions.drop("que_u3");
        assertFalse(OpenCodeAgentQuestions.hasPendingQuestion(), "drop must only clear the entry");
        assertTrue(rejected.get(), "drop must not fire the reject sink");

        OpenCodeAgentQuestions.present(ask, ignored -> { }, () -> rejected.set(false));
        OpenCodeAgentQuestions.cancel("que_u3");
        assertFalse(rejected.get(), "cancel must run the reject sink");
        assertFalse(OpenCodeAgentQuestions.hasPendingQuestion());
    }
}
