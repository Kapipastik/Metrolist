/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.videoexport

import com.metrolist.shared.model.LyricsEntry
import com.metrolist.shared.model.LyricsTimingKind
import com.metrolist.shared.model.WordTimestamp

/** Everything the frame renderer and the muxer need to export the playing song as a lyrics video. */
data class VideoExportParams(
    val songId: String,
    val title: String,
    val artist: String,
    val thumbnailUrl: String?,
    val durationMs: Long,
    val audioUri: String?,
    val lyrics: List<LyricsEntry>,
    val timingKind: LyricsTimingKind,
    /** One of [com.metrolist.shared.settings.PlayerBackgroundStyle] names. */
    val backgroundStyle: String,
    /** ARGB colors extracted from the artwork, driving the gradient / liquid backgrounds. */
    val gradientColors: List<Int>,
    val dominantColor: Int,
    /** ARGB color of the player surface, used by the SOLID background. */
    val solidBackgroundColor: Int,
    /** ARGB text color matching the player (white over artwork, onSurface over solid, ...). */
    val textColor: Int,
    /** ARGB accent for the progress line, matching the player color scheme primary. */
    val accentColor: Int,
    /** Lyrics settings mirrored from [com.metrolist.shared.settings.Settings]. */
    val lyricsTextSize: Float,
    val lyricsLineSpacing: Float,
    val lyricsTextPosition: String,
    val sliderTrackThicknessDp: Float,
)

/** Mirrors LyricsUtils.lyricsTimingKind, which is internal to the shared module. */
fun computeVideoTimingKind(entries: List<LyricsEntry>): LyricsTimingKind {
    if (entries.any { entry -> entry.words.orEmpty().any { !it.isLineTimed && it.endTime > it.startTime } }) {
        return LyricsTimingKind.WORD_SYNCED
    }
    val lines =
        entries.filter {
            it.text.isNotBlank() || !it.backgroundText.isNullOrBlank() || !it.words.isNullOrEmpty()
        }
    val hasLineTiming =
        if (lines.size == 1) {
            lines.single().let { it.time > 0L || (it.endTime ?: 0L) > 0L }
        } else {
            lines.any { it.time != lines.first().time }
        }
    return if (hasLineTiming) LyricsTimingKind.LINE_SYNCED else LyricsTimingKind.UNSYNCED
}

fun WordTimestamp.isUsableTiming(): Boolean = !isLineTimed && !isBackground && endTime > startTime

enum class VideoExportStage {
    PREPARING,
    DOWNLOADING_AUDIO,
    DECODING_AUDIO,
    ENCODING,
    SAVING,
    DONE,
    FAILED,
    CANCELLED,
}

data class VideoExportState(
    val stage: VideoExportStage,
    val fraction: Float = 0f,
    val error: String? = null,
    val savedTo: String? = null,
) {
    val isRunning: Boolean
        get() = stage in setOf(VideoExportStage.PREPARING, VideoExportStage.DOWNLOADING_AUDIO, VideoExportStage.DECODING_AUDIO, VideoExportStage.ENCODING, VideoExportStage.SAVING)
}
