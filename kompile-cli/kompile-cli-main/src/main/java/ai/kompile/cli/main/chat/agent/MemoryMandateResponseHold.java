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

/**
 * The text an agent streams before its turn's memory call, kept off the screen.
 *
 * <p>The memory mandate makes memory each turn's first action: tools other than memory are
 * refused until it runs, so text written before it never reaches the user. Held text is
 * dropped when the agent goes on to call a tool (the refused tool, or memory itself) and when
 * memory runs; the agent says it again afterwards. It is shown only when the turn ends on it
 * without a memory call (corrections exhausted, mandate unenforceable), so nothing is lost.</p>
 */
final class MemoryMandateResponseHold {

    private final StringBuilder held = new StringBuilder();
    /** The model ended its response on the held text (tried to end the turn). */
    private boolean endedTurn;

    /**
     * A streamed chunk. Returns the text to render now, or {@code null} when it is held.
     * Once the turn has its memory call ({@code holding} false), text from before it is
     * dropped and the chunk renders. While holding, a chunk after an ended response replaces
     * that response: the provider kept the turn going, so the agent answers again.
     */
    synchronized String offer(String chunk, boolean holding) {
        if (chunk == null || chunk.isEmpty()) return null;
        if (!holding) {
            discard();
            return chunk;
        }
        if (endedTurn) discard();
        held.append(chunk);
        return null;
    }

    /** The model finished a response without a tool call. */
    synchronized void modelEndedTurn() {
        if (!held.isEmpty()) endedTurn = true;
    }

    /** A tool call is starting: text written before the turn's memory call is dropped. */
    synchronized void beforeTool() {
        discard();
    }

    /** The turn ends on the held text: returns it for rendering, {@code null} if none. */
    synchronized String release() {
        endedTurn = false;
        if (held.isEmpty()) return null;
        String out = held.toString();
        held.setLength(0);
        return out;
    }

    /** Drop the held text. */
    synchronized void discard() {
        held.setLength(0);
        endedTurn = false;
    }

    synchronized boolean isEmpty() {
        return held.isEmpty();
    }
}
