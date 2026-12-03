package com.music.bitchord.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.music.bitchord.data.AiMusicFilter
import com.music.bitchord.data.model.ShelfItem
import com.music.bitchord.data.model.Song
import com.music.bitchord.sharedui.resources.*
import org.jetbrains.compose.resources.stringResource

/**
 * Whether rows draw the "AI Slop" badge, set once at the app root from the
 * aggressive-mode setting.
 *
 * The badge is a UI mode, not a filter: when this is on, the row stays where it
 * is and says what playback is about to do with it.
 */
val LocalAiSlopBadges = compositionLocalOf { false }

/**
 * The filter's current rules, provided as a composition local rather than
 * collected per row.
 *
 * Reading it here is what makes an already-composed list follow a refreshed
 * SoundProof dump or a new personal block. The actual decision still belongs
 * to [AiMusicFilter.blocks], the one place that owns the matching rules.
 */
val LocalAiMusicFilterState = compositionLocalOf { AiMusicFilter.State() }

/** Whether [song] should carry the badge in the current composition. */
@Composable
fun rememberAiSlop(song: Song): Boolean {
    // Both reads are deliberate: the mode decides whether a badge is drawn at
    // all, and the filter state is what recomposes a list already on screen
    // when a SoundProof refresh or a new personal block changes the answer.
    val badges = LocalAiSlopBadges.current
    LocalAiMusicFilterState.current
    return badges && AiMusicFilter.blocks(song)
}

/**
 * Whether a home card — a Recents row, a shelf item — should carry the badge.
 *
 * History-like shelves are never filtered, so this is the only way their rows
 * can say what playback is about to do with them.
 */
@Composable
fun rememberAiSlop(item: ShelfItem): Boolean {
    val badges = LocalAiSlopBadges.current
    LocalAiMusicFilterState.current
    return badges && AiMusicFilter.blocks(item)
}

/** A small outlined badge naming a track the playback filter will skip. */
@Composable
fun AiSlopBadge(
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.error,
) {
    Text(
        text = stringResource(Res.string.ai_slop_badge),
        style = MaterialTheme.typography.labelSmall,
        color = tint,
        maxLines = 1,
        overflow = TextOverflow.Clip,
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(tint.copy(alpha = 0.14f))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}
