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

package ai.kompile.cli.main.chat.agent;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MemoryMandateResponseHoldTest {

    @Test
    void textPassesStraightThroughOnceMemoryRan() {
        MemoryMandateResponseHold hold = new MemoryMandateResponseHold();
        assertEquals("answer", hold.offer("answer", false));
        assertTrue(hold.isEmpty());
    }

    @Test
    void narrationBeforeTheTurnsMemoryCallIsDropped() {
        MemoryMandateResponseHold hold = new MemoryMandateResponseHold();
        assertNull(hold.offer("Checking ", true));
        assertNull(hold.offer("the log.", true));
        hold.beforeTool();
        assertTrue(hold.isEmpty(), "text before memory never reaches the screen");
        assertNull(hold.release());
    }

    @Test
    void textHeldWhenMemoryRunsIsDroppedForWhatFollows() {
        MemoryMandateResponseHold hold = new MemoryMandateResponseHold();
        hold.offer("premature", true);
        hold.modelEndedTurn();
        assertEquals("final", hold.offer("final", false));
        assertNull(hold.release());
    }

    @Test
    void anEndedResponseTheProviderKeptGoingIsReplaced() {
        MemoryMandateResponseHold hold = new MemoryMandateResponseHold();
        hold.offer("premature answer", true);
        hold.modelEndedTurn();
        assertNull(hold.offer("second try", true));
        assertEquals("second try", hold.release(), "the turn may still end on the latest answer");
    }

    @Test
    void releaseAndDiscardEmptyTheHold() {
        MemoryMandateResponseHold hold = new MemoryMandateResponseHold();
        hold.offer("answer", true);
        assertEquals("answer", hold.release());
        assertNull(hold.release());
        hold.offer("answer", true);
        hold.discard();
        assertNull(hold.release());
    }
}
