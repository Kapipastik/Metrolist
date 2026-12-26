/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.videoexport

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.mutableStateOf
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** App-scoped controller: one export at a time, progress exposed to the Compose dialog. */
object VideoExportController {
    val state: MutableState<VideoExportState?> = mutableStateOf(null)

    private const val EXPORT_SUBFOLDER = "Metrolist"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cancelled = AtomicBoolean(false)
    private val dismissed = AtomicBoolean(false)
    private var job: Job? = null

    fun start(
        context: Context,
        params: VideoExportParams,
    ) {
        if (job?.isActive == true) return
        cancelled.set(false)
        dismissed.set(false)
        state.value = VideoExportState(VideoExportStage.PREPARING, 0f)
        job =
            scope.launch {
                val appContext = context.applicationContext
                try {
                    val workDir = File(appContext.cacheDir, "video_export").apply { mkdirs() }
                    val outFile = File(workDir, "export.mp4")
                    outFile.delete()

                    val client = VideoExportNetwork.client()
                    VideoExportEngine.export(
                        context = appContext,
                        params = params,
                        outFile = outFile,
                        cancelled = cancelled,
                        client = client,
                        onProgress = { stage, fraction ->
                            if (!dismissed.get()) state.value = VideoExportState(stage, fraction)
                        },
                    )

                    if (!dismissed.get()) state.value = VideoExportState(VideoExportStage.SAVING, 1f)
                    val savedName = buildSavedFileName(params)
                    val savedTo = saveVideo(appContext, outFile, savedName, cancelled)
                    outFile.delete()
                    if (!dismissed.get()) {
                        state.value =
                            VideoExportState(VideoExportStage.DONE, 1f, savedTo = savedTo?.toString() ?: savedName)
                    }
                } catch (error: VideoExportCancelledException) {
                    if (!dismissed.get()) state.value = VideoExportState(VideoExportStage.CANCELLED, 0f)
                } catch (error: Exception) {
                    if (dismissed.get()) {
                        // The dialog was closed; the export was cancelled as well.
                    } else if (cancelled.get()) {
                        state.value = VideoExportState(VideoExportStage.CANCELLED, 0f)
                    } else {
                        state.value = VideoExportState(VideoExportStage.FAILED, 0f, error = error.message ?: error.javaClass.simpleName)
                    }
                }
            }
    }

    fun cancel() {
        cancelled.set(true)
    }

    /** Closes the dialog; a running export is cancelled first and its state updates are dropped. */
    fun dismiss() {
        dismissed.set(true)
        cancelled.set(true)
        state.value = null
    }

    private fun buildSavedFileName(params: VideoExportParams): String {
        val base = if (params.artist.isNotBlank()) "${params.title} - ${params.artist}" else params.title
        val sanitized = base.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().take(120)
        return if (sanitized.isBlank()) "metrolist_video.mp4" else "$sanitized.mp4"
    }

    /** Saves the finished MP4 to Downloads/Metrolist (MediaStore on Android 10+, file API below). */
    private suspend fun saveVideo(
        context: Context,
        source: File,
        fileName: String,
        cancelled: AtomicBoolean,
    ): Uri? =
        withContext(Dispatchers.IO) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val values =
                    ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                        put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$EXPORT_SUBFOLDER")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                val target =
                    resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: throw IllegalStateException("Could not create the video file in Downloads")
                try {
                    resolver.openOutputStream(target)?.use { output ->
                        source.inputStream().use { input -> input.copyTo(output) }
                    } ?: throw IllegalStateException("Could not open the video file for writing")
                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(target, values, null, null)
                } catch (error: Exception) {
                    resolver.delete(target, null, null)
                    throw error
                }
                target
            } else {
                val fallbackDir =
                    File(
                        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                        EXPORT_SUBFOLDER,
                    )
                val dir =
                    if (fallbackDir.canWrite() || fallbackDir.mkdirs()) {
                        fallbackDir
                    } else {
                        File(context.getExternalFilesDir(null), EXPORT_SUBFOLDER).apply { mkdirs() }
                    }
                val target = File(dir, fileName)
                source.copyTo(target, overwrite = true)
                Uri.fromFile(target)
            }
        }
}

/** Small holder so the controller and the engine share one configured client. */
object VideoExportNetwork {
    private val client by lazy {
        okhttp3.OkHttpClient
            .Builder()
            .connectTimeout(20, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    fun client(): okhttp3.OkHttpClient = client
}
