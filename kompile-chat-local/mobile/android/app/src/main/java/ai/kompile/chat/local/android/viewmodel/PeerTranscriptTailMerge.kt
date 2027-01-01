package ai.kompile.chat.local.android.viewmodel

import ai.kompile.chat.local.android.harness.HarnessPeerChatTranscriptUi

/**
 * Pure-JVM merge helper for real-time peer chat tailing.
 *
 * Merges a freshly polled tail window ([latest]) onto an open [current] transcript while:
 * 1. Preserving any earlier turns the user previously loaded via "Load older messages".
 * 2. Returning `null` when nothing changed so Compose/UI skips needless recompositions.
 */
object PeerTranscriptTailMerge {

    fun merge(
        current: HarnessPeerChatTranscriptUi,
        latest: HarnessPeerChatTranscriptUi,
    ): HarnessPeerChatTranscriptUi? {
        if (!current.peer.equals(latest.peer, ignoreCase = true) ||
            current.sessionId != latest.sessionId
        ) {
            return latest
        }

        val mergedStartIndex: Int
        val mergedHasMore: Boolean
        val mergedNextBefore: Int?
        val mergedTurns = if (current.startIndex < latest.startIndex) {
            val prefixCount = (latest.startIndex - current.startIndex).coerceAtMost(current.turns.size)
            mergedStartIndex = current.startIndex
            mergedHasMore = current.hasMore
            mergedNextBefore = current.nextBefore
            current.turns.take(prefixCount) + latest.turns
        } else {
            mergedStartIndex = latest.startIndex
            mergedHasMore = latest.hasMore
            mergedNextBefore = latest.nextBefore
            latest.turns
        }

        val merged = current.copy(
            title = latest.title.ifBlank { current.title },
            workingDirectory = latest.workingDirectory.ifBlank { current.workingDirectory },
            projectName = latest.projectName.ifBlank { current.projectName },
            totalTurns = latest.totalTurns.coerceAtLeast(mergedTurns.size),
            startIndex = mergedStartIndex,
            hasMore = mergedHasMore,
            nextBefore = mergedNextBefore,
            externallyActive = latest.externallyActive,
            activeReason = latest.activeReason,
            route = latest.route.ifBlank { current.route },
            model = latest.model.ifBlank { current.model },
            provider = latest.provider.ifBlank { current.provider },
            thinkingLevel = latest.thinkingLevel.ifBlank { current.thinkingLevel },
            turns = mergedTurns,
        )

        return if (merged == current) null else merged
    }
}
