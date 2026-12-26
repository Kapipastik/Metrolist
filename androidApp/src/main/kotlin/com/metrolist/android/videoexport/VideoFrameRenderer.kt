/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.videoexport

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.text.TextPaint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextUtils
import androidx.core.graphics.ColorUtils
import com.metrolist.shared.model.LyricsEntry
import com.metrolist.shared.model.LyricsTimingKind
import com.metrolist.shared.utils.formatDuration
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import okhttp3.OkHttpClient
import okhttp3.Request

/**
 * Paints one video frame that mirrors the expanded player: the player background style,
 * the cover and title row, the karaoke lyrics line wipe and the progress bar with timers.
 *
 * The canvas space uses a fixed density of 2.5 so that every dp/sp value from the player
 * layout maps to a stable pixel size at 1080x1440.
 */
class VideoFrameRenderer(
    private val params: VideoExportParams,
) {
    private val density = 2.5f
    private val width = 1080f
    private val height = 1440f
    private val hPad = 24f * density
    private val topPad = 16f * density

    private val coverSize = 48f * density
    private val coverRadius = 8f * density
    private val coverTitleGap = 12f * density

    private val titleTextSize = 22f * density
    private val artistTextSize = 15f * density

    private val lyricsBaseSize = params.lyricsTextSize * density
    private val lineHeight = lyricsBaseSize * params.lyricsLineSpacing

    private val bottomPad = 24f * density
    private val timesTextSize = 12f * density
    private val timesTrackGap = 6f * density
    private val sliderHPad = 4f * density
    private val trackThickness = params.sliderTrackThicknessDp.coerceIn(2f, 10f) * density
    private val thumbRadius = max(8f * density, trackThickness)

    private val textColor: Int = params.textColor
    private val accentColor: Int = params.accentColor
    private val unlitAlpha = 0.35f

    private val titlePaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = titleTextSize
            color = textColor
            letterSpacing = -0.014f
        }
    private val artistPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = artistTextSize
            color = textColor
        }
    private val lyricPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            textSize = lyricsBaseSize
            color = textColor
            letterSpacing = -0.014f
        }
    private val timesPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            textSize = timesTextSize
            color = textColor
        }
    private val scrimPaint = Paint()
    private val coverPaint =
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val blurPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val blobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var coverBitmap: Bitmap? = null
    private var blurredBitmap: Bitmap? = null

    private val gradientColors: List<Int> =
        run {
            val fromArtwork = params.gradientColors
            when {
                fromArtwork.size >= 3 -> fromArtwork
                fromArtwork.isNotEmpty() ->
                    listOf(
                        fromArtwork[0],
                        ColorUtils.blendARGB(fromArtwork[0], Color.BLACK, 0.3f),
                        Color.BLACK,
                    )
                else ->
                    listOf(
                        params.dominantColor,
                        ColorUtils.blendARGB(params.dominantColor, Color.BLACK, 0.3f),
                        Color.BLACK,
                    )
            }
        }

    private val isWordSynced = params.timingKind == LyricsTimingKind.WORD_SYNCED
    private val sortedLyrics: List<LyricsEntry> = params.lyrics.sortedBy { it.time }

    private data class MainLine(
        val entry: LyricsEntry,
        val text: String,
        val wordStartOffsets: IntArray?,
        val wordEndOffsets: IntArray?,
        val wordStartsMs: LongArray?,
        val wordEndsMs: LongArray?,
        val startMs: Long,
        val endMs: Long,
    )

    /** Loads the cover and precomputes the blurred background bitmap. Call once, off the UI thread. */
    fun prepare(client: OkHttpClient) {
        val url = params.thumbnailUrl ?: return
        val bytes =
            runCatching {
                client
                    .newCall(Request.Builder().url(url).build())
                    .execute()
                    .use { response ->
                        if (!response.isSuccessful) null else response.body?.bytes()
                    }
            }.getOrNull() ?: return
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return
        coverBitmap = decoded
        // Heavy downscale + smooth upscale reproduces the player's 180dp background blur cheaply.
        val smallWidth = 48
        val smallHeight = max(16, (decoded.height.toLong() * smallWidth / decoded.width).toInt())
        blurredBitmap = Bitmap.createScaledBitmap(decoded, smallWidth, smallHeight, true)
    }

    fun renderFrame(
        canvas: Canvas,
        positionMs: Long,
        durationMs: Long,
    ) {
        drawBackground(canvas, positionMs)
        drawTitleRow(canvas)
        drawLyrics(canvas, positionMs)
        drawProgress(canvas, positionMs, durationMs)
    }

    // ---- background -------------------------------------------------------------

    private fun drawBackground(
        canvas: Canvas,
        positionMs: Long,
    ) {
        when (params.backgroundStyle) {
            "BLURRED_ARTWORK" -> {
                drawBlurredArtwork(canvas)
                scrim(canvas, 0.3f)
                drawLyricsGradient(canvas)
            }

            "GRADIENT", "ANIMATED_GRADIENT" -> {
                drawGradient(canvas, positionMs, animated = params.backgroundStyle == "ANIMATED_GRADIENT")
                scrim(canvas, 0.2f)
            }

            "LIQUID" -> {
                drawLiquid(canvas, positionMs)
            }

            else -> {
                canvas.drawColor(params.solidBackgroundColor)
            }
        }
    }

    private fun drawBlurredArtwork(canvas: Canvas) {
        val bitmap = blurredBitmap
        if (bitmap == null) {
            canvas.drawColor(ColorUtils.blendARGB(params.dominantColor, Color.BLACK, 0.5f))
            return
        }
        // Center-crop the blurred artwork over the whole canvas.
        val scale = max(width / bitmap.width, height / bitmap.height)
        val dw = bitmap.width * scale
        val dh = bitmap.height * scale
        canvas.drawBitmap(
            bitmap,
            null,
            RectF((width - dw) / 2f, (height - dh) / 2f, (width + dw) / 2f, (height + dh) / 2f),
            blurPaint,
        )
    }

    private fun drawLyricsGradient(canvas: Canvas) {
        scrimPaint.shader =
            LinearGradient(
                0f, 0f, 0f, height,
                intArrayOf(
                    ColorUtils.setAlphaComponent(Color.WHITE, (0.12f * 255).toInt()),
                    Color.TRANSPARENT,
                    ColorUtils.setAlphaComponent(Color.BLACK, (0.42f * 255).toInt()),
                ),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        canvas.drawRect(0f, 0f, width, height, scrimPaint)
        scrimPaint.shader = null
    }

    private fun drawGradient(
        canvas: Canvas,
        positionMs: Long,
        animated: Boolean,
    ) {
        val colors = IntArray(3)
        val positions = floatArrayOf(0f, 0.5f, 1f)
        if (animated && gradientColors.size >= 2) {
            // Same phase clock as rememberAnimatedGradientStops: phase += elapsedMs * 0.00025.
            val phase = (positionMs * 0.00025f) % gradientColors.size
            val baseIndex = floor(phase).toInt()
            val fraction = phase - baseIndex
            colors[0] = cyclingBlend(baseIndex + 0, fraction)
            colors[1] = cyclingBlend(baseIndex + 1, fraction)
            colors[2] = cyclingBlend(baseIndex + 2, fraction)
        } else if (gradientColors.size >= 3) {
            colors[0] = gradientColors[0]
            colors[1] = gradientColors[1]
            colors[2] = gradientColors[2]
        } else {
            colors[0] = gradientColors[0]
            colors[1] = gradientColors[0]
            colors[2] = gradientColors[gradientColors.size - 1]
        }
        scrimPaint.shader =
            LinearGradient(0f, 0f, 0f, height, colors, positions, Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, width, height, scrimPaint)
        scrimPaint.shader = null
    }

    private fun cyclingBlend(
        index: Int,
        fraction: Float,
    ): Int {
        val start = gradientColors[index % gradientColors.size]
        val stop = gradientColors[(index + 1) % gradientColors.size]
        return ColorUtils.blendARGB(start, stop, fraction)
    }

    /** Approximation of the Liquid background: blurred artwork with slowly drifting color blobs. */
    private fun drawLiquid(
        canvas: Canvas,
        positionMs: Long,
    ) {
        drawBlurredArtwork(canvas)
        scrim(canvas, 0.55f)
        val t = positionMs / 1000f
        gradientColors.take(3).forEachIndexed { index, color ->
            val speed = 0.11f + index * 0.045f
            val cx = width * (0.28f + 0.44f * (0.5f + 0.5f * sin(t * speed * 2f * Math.PI.toFloat() + index * 2.1f)))
            val cy = height * (0.30f + 0.40f * (0.5f + 0.5f * sin(t * (speed + 0.03f) * 2f * Math.PI.toFloat() + index * 4.2f)))
            val radius = height * (0.40f + index * 0.06f)
            blobPaint.shader =
                RadialGradient(
                    cx, cy, radius,
                    intArrayOf(
                        ColorUtils.setAlphaComponent(color, (0.5f * 255).toInt()),
                        ColorUtils.setAlphaComponent(color, 0),
                    ),
                    floatArrayOf(0f, 1f),
                    Shader.TileMode.CLAMP,
                )
            canvas.drawCircle(cx, cy, radius, blobPaint)
        }
        blobPaint.shader = null
        scrim(canvas, 0.15f)
    }

    private fun scrim(
        canvas: Canvas,
        alpha: Float,
    ) {
        scrimPaint.shader = null
        scrimPaint.color = ColorUtils.setAlphaComponent(Color.BLACK, (alpha * 255).toInt())
        canvas.drawRect(0f, 0f, width, height, scrimPaint)
    }

    // ---- cover + title row ------------------------------------------------------

    private fun drawTitleRow(canvas: Canvas) {
        val cover = coverBitmap
        val left = hPad
        val top = topPad
        val right = left + coverSize
        val bottom = top + coverSize
        if (cover != null) {
            coverPaint.shader = BitmapShader(cover, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            canvas.drawRoundRect(RectF(left, top, right, bottom), coverRadius, coverRadius, coverPaint)
            coverPaint.shader = null
        } else {
            fillPaint.color = ColorUtils.blendARGB(params.dominantColor, Color.BLACK, 0.4f)
            canvas.drawRoundRect(RectF(left, top, right, bottom), coverRadius, coverRadius, fillPaint)
        }

        val textX = right + coverTitleGap
        val maxWidth = width - textX - hPad
        val title = TextUtils.ellipsize(params.title, titlePaint, maxWidth, TextUtils.TruncateAt.END).toString()
        canvas.drawText(title, textX, top + coverSize / 2f - 6f * density, titlePaint)

        val artist = TextUtils.ellipsize(params.artist, artistPaint, maxWidth, TextUtils.TruncateAt.END).toString()
        artistPaint.alpha = (0.7f * 255).toInt()
        canvas.drawText(artist, textX, top + coverSize / 2f + 22f * density, artistPaint)
        artistPaint.alpha = 255
    }

    // ---- lyrics -----------------------------------------------------------------

    private fun buildMainLine(
        entry: LyricsEntry,
        next: LyricsEntry?,
    ): MainLine {
        val words = entry.words.orEmpty().filter { it.isUsableTiming() }
        val wordCount = words.size
        val startOffsets = IntArray(wordCount)
        val endOffsets = IntArray(wordCount)
        val startsMs = LongArray(wordCount)
        val endsMs = LongArray(wordCount)
        val builder = StringBuilder()
        words.forEachIndexed { index, word ->
            builder.append(word.text)
            if (word.hasTrailingSpace) builder.append(' ')
            startOffsets[index] = builder.length - word.text.length
            endOffsets[index] = builder.length - if (word.hasTrailingSpace) 1 else 0
            startsMs[index] = (word.startTime * 1000).toLong()
            endsMs[index] = (word.endTime * 1000).toLong()
        }
        val text = if (wordCount > 0) builder.toString().trimEnd() else entry.text
        val endMs =
            entry.endTime
                ?: entry.words?.maxOfOrNull { (it.endTime * 1000).toLong() }
                ?: next?.time
                ?: (entry.time + 5_000L)
        val hasWords = wordCount > 0
        return MainLine(
            entry = entry,
            text = text,
            wordStartOffsets = if (hasWords) startOffsets else null,
            wordEndOffsets = if (hasWords) endOffsets else null,
            wordStartsMs = if (hasWords) startsMs else null,
            wordEndsMs = if (hasWords) endsMs else null,
            startMs = entry.time,
            endMs = max(endMs, entry.time + 1L),
        )
    }

    private fun activeLineIndex(positionMs: Long): Int {
        // Same 190ms highlight look-ahead as the lyrics view.
        val pos = positionMs + 190L
        var index = -1
        for (i in sortedLyrics.indices) {
            if (sortedLyrics[i].time <= pos) index = i else break
        }
        return index
    }

    private fun drawLyrics(
        canvas: Canvas,
        positionMs: Long,
    ) {
        if (sortedLyrics.isEmpty()) return
        val active = activeLineIndex(positionMs)
        if (active < 0) return

        val lyricsTop = topPad + coverSize + 24f * density
        val lyricsBottom = height - bottomPad - timesTextSize - timesTrackGap - trackThickness - thumbRadius - 16f * density
        val centerY = (lyricsTop + lyricsBottom) / 2f

        for (offset in -2..2) {
            val index = active + offset
            if (index < 0 || index >= sortedLyrics.size) continue
            val entry = sortedLyrics[index]
            if (entry.text.isBlank() && entry.words.isNullOrEmpty()) continue
            val line = buildMainLine(entry, sortedLyrics.getOrNull(index + 1))

            val scale =
                when (offset) {
                    0 -> 1f
                    -1, 1 -> 0.97f
                    else -> 0.93f
                }
            // Every line is drawn dimmed first; the active line gets the full-color wipe on top.
            drawLineAt(canvas, line, centerY + offset * lineHeight, scale, unlitAlpha, if (offset == 0) positionMs else -1L)
        }
    }

    private fun drawLineAt(
        canvas: Canvas,
        line: MainLine,
        centerY: Float,
        scale: Float,
        alpha: Float,
        wipePositionMs: Long,
    ) {
        val size = lyricsBaseSize * scale
        lyricPaint.textSize = size
        val textWidth = lyricPaint.measureText(line.text)
        val maxWidth = width - 2f * hPad
        val drawnWidth = min(textWidth, maxWidth)
        if (textWidth > maxWidth) lyricPaint.textSize = size * (maxWidth / textWidth)

        val lineX =
            when (params.lyricsTextPosition.uppercase()) {
                "LEFT" -> hPad
                "RIGHT" -> width - hPad - drawnWidth
                else -> (width - drawnWidth) / 2f
            }

        val fm = lyricPaint.fontMetrics
        val baseline = centerY - (fm.ascent + fm.descent) / 2f

        lyricPaint.alpha = (alpha * 255).toInt()
        canvas.drawText(line.text, lineX, baseline, lyricPaint)
        lyricPaint.alpha = 255

        if (wipePositionMs < 0L) return

        val wipeX = computeWipeX(line, lineX, drawnWidth, wipePositionMs)
        if (wipeX > lineX) {
            canvas.save()
            canvas.clipRect(0f, baseline + fm.ascent, wipeX, baseline + fm.descent)
            canvas.drawText(line.text, lineX, baseline, lyricPaint)
            canvas.restore()
        }
    }

    /** The Apple-style wipe: everything left of [computeWipeX] is lit, the rest stays dimmed. */
    private fun computeWipeX(
        line: MainLine,
        lineX: Float,
        drawnWidth: Float,
        positionMs: Long,
    ): Float {
        if (positionMs >= line.endMs) return lineX + drawnWidth

        val useWords = isWordSynced && line.wordStartOffsets != null && line.wordStartsMs != null
        if (!useWords) {
            val progress =
                (positionMs - line.startMs).coerceIn(0L, max(1L, line.endMs - line.startMs)).toFloat() /
                    (line.endMs - line.startMs).coerceAtLeast(1L)
            return lineX + drawnWidth * progress
        }

        val starts = line.wordStartsMs!!
        var wordIndex = -1
        for (i in starts.indices) {
            if (starts[i] <= positionMs) wordIndex = i else break
        }
        if (wordIndex < 0) return lineX

        val startOffset = line.wordStartOffsets!![wordIndex]
        val endOffset = min(line.wordEndOffsets!![wordIndex], line.text.length)
        val wordStart = starts[wordIndex]
        val wordEnd = line.wordEndsMs!![wordIndex]
        val progress =
            ((positionMs - wordStart).coerceIn(0L, max(1L, wordEnd - wordStart))).toFloat() /
                (wordEnd - wordStart).coerceAtLeast(1L)
        return lineX + lyricPaint.measureText(line.text, 0, startOffset) +
            lyricPaint.measureText(line.text, startOffset, endOffset) * progress
    }

    // ---- progress bar -----------------------------------------------------------

    private fun drawProgress(
        canvas: Canvas,
        positionMs: Long,
        durationMs: Long,
    ) {
        val fraction = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f

        val timesBaseline = height - bottomPad
        val trackTop = timesBaseline - timesTextSize - timesTrackGap - trackThickness
        val trackBottom = trackTop + trackThickness
        val trackLeft = sliderHPad
        val trackRight = width - sliderHPad
        val radius = trackThickness / 2f

        // Same colors as PlayerProgressSlider: accent track, inactive part at 30% alpha.
        fillPaint.color = ColorUtils.setAlphaComponent(accentColor, (0.3f * 255).toInt())
        canvas.drawRoundRect(RectF(trackLeft, trackTop, trackRight, trackBottom), radius, radius, fillPaint)

        val playedX = trackLeft + (trackRight - trackLeft) * fraction
        fillPaint.color = accentColor
        if (playedX - trackLeft > 1f) {
            canvas.drawRoundRect(
                RectF(trackLeft, trackTop, max(playedX, trackLeft + radius * 2f), trackBottom),
                radius, radius, fillPaint,
            )
        }

        fillPaint.color = accentColor
        canvas.drawCircle(playedX, (trackTop + trackBottom) / 2f, thumbRadius, fillPaint)

        timesPaint.alpha = (0.75f * 255).toInt()
        val timesTop = trackBottom + timesTrackGap
        canvas.drawText(formatDuration(positionMs), trackLeft, timesTop + timesTextSize, timesPaint)
        val total = formatDuration(durationMs)
        canvas.drawText(total, trackRight - timesPaint.measureText(total), timesTop + timesTextSize, timesPaint)
        timesPaint.alpha = 255
    }

    fun release() {
        coverBitmap?.recycle()
        blurredBitmap?.recycle()
        coverBitmap = null
        blurredBitmap = null
    }
}
