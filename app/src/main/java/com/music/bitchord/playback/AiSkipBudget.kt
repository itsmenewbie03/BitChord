package com.music.bitchord.playback

import androidx.media3.common.MediaItem
import com.music.bitchord.data.AiMusicFilter

/** Whether the AI filter would skip this queued item. Local files never match. */
internal fun MediaItem.isAiBlocked(): Boolean = AiMusicFilter.blocks(toSong())

/**
 * How many AI-blocked tracks in a row may be walked past before playback stops
 * instead of disappearing down a whole queue of them.
 *
 * The filter's playback rule is deliberately unconditional: a blocked track is
 * never listened to, no matter which page it was tapped from. That is the right
 * answer for one bad recommendation and the wrong one for a playlist that is
 * AI end to end — skipping forever looks like playback is broken. This budget
 * is the brake, and it is a separate, pure object so the exact off-by-one can
 * be tested without a player.
 *
 * A clean track resets the run. [evaluate] is idempotent for the same queue
 * entry, because one track can be reported current by more than one path (a
 * normal transition, a crossfade handoff, a version swap) and each of those
 * must not spend a second skip. The index is part of that identity on purpose:
 * a playlist may hold the same blocked track twice in a row, and the second
 * copy is a different entry that still has to be skipped.
 */
class AiSkipBudget(
    private val maxSkips: Int = MAX_CONSECUTIVE_AI_SKIPS,
) {

    enum class Verdict {
        /** Not blocked; any previous run is over. */
        CLEAN,

        /** Blocked and inside the budget: move on to the next track. */
        SKIP,

        /** Blocked and over the budget: stop and say so. */
        STOP,

        /** This exact queue entry was already judged; do nothing more. */
        ALREADY_HANDLED,
    }

    private var consecutive = 0
    private var lastBlockedId: String? = null
    private var lastBlockedIndex = -1

    /** How many blocked tracks the current run has reached. */
    val consecutiveBlocked: Int
        get() = consecutive

    fun evaluate(mediaId: String?, queueIndex: Int, blocked: Boolean): Verdict {
        if (!blocked) {
            reset()
            return Verdict.CLEAN
        }
        if (queueIndex == lastBlockedIndex && mediaId != null && mediaId == lastBlockedId) {
            return Verdict.ALREADY_HANDLED
        }
        consecutive++
        lastBlockedId = mediaId
        lastBlockedIndex = queueIndex
        return if (consecutive > maxSkips) Verdict.STOP else Verdict.SKIP
    }

    /** Starts a new run, e.g. because the listener chose a track themselves. */
    fun reset() {
        consecutive = 0
        lastBlockedId = null
        lastBlockedIndex = -1
    }

    companion object {
        /**
         * Ten is enough to clear a short run of AI tracks at the head of an
         * otherwise real queue, without turning a wholly AI playlist into an
         * endless seek loop.
         */
        const val MAX_CONSECUTIVE_AI_SKIPS = 10
    }
}
