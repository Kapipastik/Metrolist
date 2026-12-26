/*
 * Metrolist Project (C) 2026
 * Licensed under GPL-3.0 | See git history for contributors
 */

package com.metrolist.android.videoexport

import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.view.Surface
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

class VideoExportCancelledException : Exception("Video export cancelled")

/**
 * Renders the playing song into a 1080x1440 MP4: the audio stream is decoded to PCM and
 * re-encoded as AAC, while [VideoFrameRenderer] paints every frame into an H.264 encoder.
 */
object VideoExportEngine {
    const val VIDEO_WIDTH = 1080
    const val VIDEO_HEIGHT = 1440
    const val TARGET_FPS = 60
    const val FALLBACK_FPS = 30

    private const val VIDEO_BIT_RATE = 12_000_000
    private const val AUDIO_BIT_RATE = 192_000
    private const val I_FRAME_INTERVAL = 2
    private const val AAC_SAMPLES_PER_FRAME = 1024

    private const val MIME_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
    private const val MIME_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC

    suspend fun export(
        context: android.content.Context,
        params: VideoExportParams,
        outFile: File,
        cancelled: AtomicBoolean,
        client: OkHttpClient,
        onProgress: (VideoExportStage, Float) -> Unit,
    ) {
        withContext(Dispatchers.IO) {
            val workDir = outFile.parentFile ?: File(".")
            val audioFile = File(workDir, "export_audio_source.bin")
            val pcmFile = File(workDir, "export_audio_pcm.raw")

            try {
                checkCancelled(cancelled)
                onProgress(VideoExportStage.PREPARING, 0f)

                // 1. Get a local copy of the audio stream.
                val source = resolveAudioSource(params.audioUri, audioFile, cancelled, client, onProgress)

                // 2. Decode audio to raw PCM.
                onProgress(VideoExportStage.DECODING_AUDIO, 0f)
                val pcm = decodeToPcm(source, pcmFile, cancelled, onProgress)

                // 3. Encode the PCM as AAC and collect the samples.
                onProgress(VideoExportStage.ENCODING, 0.02f)
                val audio = encodeAac(pcm, cancelled) { fraction ->
                    onProgress(VideoExportStage.ENCODING, 0.02f + fraction * 0.08f)
                }

                // 4. Render and encode the video, then mux both tracks.
                val renderer = VideoFrameRenderer(params)
                try {
                    renderer.prepare(client)
                    encodeVideoAndMux(
                        renderer = renderer,
                        outFile = outFile,
                        durationMs = params.durationMs,
                        audioFormat = audio.format,
                        audioSamples = audio.samples,
                        audioInfos = audio.infos,
                        cancelled = cancelled,
                        onProgress = { fraction -> onProgress(VideoExportStage.ENCODING, 0.1f + fraction * 0.9f) },
                    )
                } finally {
                    renderer.release()
                }
                checkCancelled(cancelled)
            } finally {
                audioFile.delete()
                pcmFile.delete()
            }
        }
    }

    private fun checkCancelled(cancelled: AtomicBoolean) {
        if (cancelled.get()) throw VideoExportCancelledException()
    }

    // ---- audio source -----------------------------------------------------------

    private fun resolveAudioSource(
        uri: String?,
        dest: File,
        cancelled: AtomicBoolean,
        client: OkHttpClient,
        onProgress: (VideoExportStage, Float) -> Unit,
    ): File {
        checkCancelled(cancelled)
        if (uri.isNullOrEmpty()) {
            throw IllegalStateException("The current song has no playable audio source")
        }
        val scheme = uri.substringBefore(':').lowercase()
        return when (scheme) {
            "file" -> File(uri.removePrefix("file://"))
            "http", "https" -> downloadAudio(uri, dest, cancelled, client, onProgress)
            else -> throw IllegalStateException("Unsupported audio source: $uri")
        }
    }

    private fun downloadAudio(
        uri: String,
        dest: File,
        cancelled: AtomicBoolean,
        client: OkHttpClient,
        onProgress: (VideoExportStage, Float) -> Unit,
    ): File {
        val request = Request.Builder().url(uri).build()
        val response = client.newCall(request).execute()
        response.use { safeResponse ->
            if (!safeResponse.isSuccessful) {
                throw IllegalStateException("Audio download failed: HTTP ${safeResponse.code}")
            }
            val body = safeResponse.body ?: throw IllegalStateException("Empty audio response")
            val total = body.contentLength()
            var written = 0L
            val buffer = ByteArray(64 * 1024)
            FileOutputStream(dest).use { output ->
                body.byteStream().use { input ->
                    while (true) {
                        checkCancelled(cancelled)
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        written += read
                        if (total > 0) onProgress(VideoExportStage.DOWNLOADING_AUDIO, (written.toFloat() / total).coerceIn(0f, 1f))
                    }
                }
            }
        }
        return dest
    }

    // ---- decode -----------------------------------------------------------------

    private data class PcmInfo(
        val file: File,
        val sampleRate: Int,
        val channels: Int,
    )

    private fun decodeToPcm(
        source: File,
        dest: File,
        cancelled: AtomicBoolean,
        onProgress: (VideoExportStage, Float) -> Unit,
    ): PcmInfo {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        try {
            FileInputStream(source).use { stream ->
                extractor.setDataSource(stream.fd)
            }
            var trackIndex = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val trackFormat = extractor.getTrackFormat(i)
                if (trackFormat.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    trackIndex = i
                    format = trackFormat
                    break
                }
            }
            if (trackIndex < 0 || format == null) {
                throw IllegalStateException("No audio track in the media source")
            }
            extractor.selectTrack(trackIndex)
            val mime = format.getString(MediaFormat.KEY_MIME)!!
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(format, null, null, 0)
            decoder.start()

            FileOutputStream(dest).use { output ->
                val bufferInfo = MediaCodec.BufferInfo()
                var sawInputEos = false
                var sawOutputEos = false
                var sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                var durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L

                while (!sawOutputEos) {
                    checkCancelled(cancelled)
                    if (!sawInputEos) {
                        val inputIndex = decoder.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val inputBuffer = decoder.getInputBuffer(inputIndex)!!
                            val sampleSize = extractor.readSampleData(inputBuffer, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEos = true
                            } else {
                                decoder.queueInputBuffer(inputIndex, 0, sampleSize, extractor.sampleTime, 0)
                                extractor.advance()
                                if (durationUs > 0) {
                                    onProgress(VideoExportStage.DECODING_AUDIO, (extractor.sampleTime.toFloat() / durationUs).coerceIn(0f, 1f))
                                }
                            }
                        }
                    }

                    val outputIndex = decoder.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            val outputFormat = decoder.outputFormat
                            sampleRate = outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            channels = outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (outputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                outputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) != android.media.AudioFormat.ENCODING_PCM_16BIT
                            ) {
                                throw IllegalStateException("Unsupported PCM encoding from the audio decoder")
                            }
                        }

                        outputIndex >= 0 -> {
                            val outputBuffer = decoder.getOutputBuffer(outputIndex)
                            if (outputBuffer != null && bufferInfo.size > 0) {
                                outputBuffer.position(bufferInfo.offset)
                                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                val chunk = ByteArray(bufferInfo.size)
                                outputBuffer.get(chunk)
                                output.write(chunk)
                            }
                            val isEos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            decoder.releaseOutputBuffer(outputIndex, false)
                            if (isEos) sawOutputEos = true
                        }
                    }
                }

                return PcmInfo(file = dest, sampleRate = sampleRate, channels = channels)
            }
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }
    }

    // ---- AAC encode -------------------------------------------------------------

    private class EncodedAudio(
        val format: MediaFormat,
        val samples: MutableList<ByteArray>,
        val infos: MutableList<MediaCodec.BufferInfo>,
    )

    private fun encodeAac(
        pcm: PcmInfo,
        cancelled: AtomicBoolean,
        onProgress: (Float) -> Unit,
    ): EncodedAudio {
        val encoder = MediaCodec.createEncoderByType(MIME_AUDIO)
        val samples = mutableListOf<ByteArray>()
        val infos = mutableListOf<MediaCodec.BufferInfo>()
        try {
            val format =
                MediaFormat.createAudioFormat(MIME_AUDIO, pcm.sampleRate, pcm.channels).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BIT_RATE)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536)
                }
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val bytesPerFrame = 2 * pcm.channels
            val chunkFrames = 4096
            val chunkBytes = chunkFrames * bytesPerFrame
            val totalBytes = pcm.file.length()
            var fedBytes = 0L
            var inputSamples = 0L // counts PCM samples fed to the encoder, drives input presentation times
            var outputSamples = 0L // counts AAC samples written out, drives muxer presentation times
            var sawInputEos = false
            var sawOutputEos = false
            val bufferInfo = MediaCodec.BufferInfo()

            FileInputStream(pcm.file).use { input ->
                val readBuffer = ByteArray(chunkBytes)
                while (!sawOutputEos) {
                    checkCancelled(cancelled)
                    if (!sawInputEos) {
                        val inputIndex = encoder.dequeueInputBuffer(10_000)
                        if (inputIndex >= 0) {
                            val inputBuffer = encoder.getInputBuffer(inputIndex)!!
                            val read = input.read(readBuffer)
                            if (read < 0) {
                                encoder.queueInputBuffer(inputIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                sawInputEos = true
                            } else {
                                inputBuffer.clear()
                                inputBuffer.put(readBuffer, 0, read)
                                val presentationUs = inputSamples * 1_000_000L / pcm.sampleRate
                                encoder.queueInputBuffer(inputIndex, 0, read, presentationUs, 0)
                                fedBytes += read
                                inputSamples += read / bytesPerFrame
                                onProgress((fedBytes.toFloat() / totalBytes).coerceIn(0f, 1f))
                            }
                        }
                    }

                    val outputIndex = encoder.dequeueOutputBuffer(bufferInfo, 10_000)
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            // The final format (with csd-0) is captured via encoder.outputFormat below.
                        }

                        outputIndex >= 0 -> {
                            val outputBuffer = encoder.getOutputBuffer(outputIndex)
                            if (outputBuffer != null && bufferInfo.size > 0) {
                                val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                                if (!isConfig) {
                                    val bytes = ByteArray(bufferInfo.size)
                                    outputBuffer.position(bufferInfo.offset)
                                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                    outputBuffer.get(bytes)
                                    val info = MediaCodec.BufferInfo()
                                    info.set(0, bufferInfo.size, outputSamples * 1_000_000L / pcm.sampleRate, bufferInfo.flags)
                                    samples.add(bytes)
                                    infos.add(info)
                                    outputSamples += AAC_SAMPLES_PER_FRAME
                                }
                            }
                            val isEos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            encoder.releaseOutputBuffer(outputIndex, false)
                            if (isEos) sawOutputEos = true
                        }
                    }
                }
            }
            return EncodedAudio(encoder.outputFormat, samples, infos)
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
        }
    }

    // ---- video encode + mux -----------------------------------------------------

    private fun encodeVideoAndMux(
        renderer: VideoFrameRenderer,
        outFile: File,
        durationMs: Long,
        audioFormat: MediaFormat,
        audioSamples: List<ByteArray>,
        audioInfos: List<MediaCodec.BufferInfo>,
        cancelled: AtomicBoolean,
        onProgress: (Float) -> Unit,
    ) {
        var fps = TARGET_FPS
        var encoder: MediaCodec? = null
        var inputSurface: Surface? = null
        var gl: GlFramePublisher? = null
        var muxer: MediaMuxer? = null
        try {
            val videoFormat =
                MediaFormat.createVideoFormat(MIME_VIDEO, VIDEO_WIDTH, VIDEO_HEIGHT).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, VIDEO_BIT_RATE)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL)
                }
            encoder = MediaCodec.createEncoderByType(MIME_VIDEO)
            try {
                encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (_: Exception) {
                // This encoder cannot do 1080x1440@60, fall back to 30.
                fps = FALLBACK_FPS
                videoFormat.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                runCatching { encoder.stop() }
                runCatching { encoder.release() }
                encoder = MediaCodec.createEncoderByType(MIME_VIDEO)
                encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            inputSurface = encoder.createInputSurface()
            encoder.start()
            gl = GlFramePublisher(inputSurface)

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var videoTrack = -1
            var audioTrack = -1
            var muxerStarted = false

            val bufferInfo = MediaCodec.BufferInfo()
            val totalFrames = ((durationMs * fps) / 1000L).coerceAtLeast(1L)
            val frame = Bitmap.createBitmap(VIDEO_WIDTH, VIDEO_HEIGHT, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(frame)
            val publisher = gl!!

            fun writeAudio() {
                if (audioTrack < 0) return
                for (i in audioSamples.indices) {
                    muxer?.writeSampleData(audioTrack, ByteBuffer.wrap(audioSamples[i]), audioInfos[i])
                }
            }

            fun drainVideo(endOfStream: Boolean) {
                while (true) {
                    val outputIndex = encoder?.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000 else 0L) ?: -1
                    when {
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                val mux = muxer!!
                                videoTrack = mux.addTrack(encoder!!.outputFormat)
                                audioTrack = mux.addTrack(audioFormat)
                                mux.start()
                                muxerStarted = true
                                writeAudio()
                            }
                        }

                        outputIndex >= 0 -> {
                            val encoded = encoder!!.getOutputBuffer(outputIndex)
                            val isConfig = bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                            val isEos = bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (encoded != null && bufferInfo.size > 0 && !isConfig && muxerStarted) {
                                encoded.position(bufferInfo.offset)
                                encoded.limit(bufferInfo.offset + bufferInfo.size)
                                muxer!!.writeSampleData(videoTrack, encoded, bufferInfo)
                            }
                            encoder!!.releaseOutputBuffer(outputIndex, false)
                            if (isEos) return
                        }

                        else -> {
                            // INFO_TRY_AGAIN_LATER: while not draining EOS just wait for the next frame;
                            // while draining keep polling until the EOS buffer arrives.
                            if (!endOfStream) return
                        }
                    }
                    checkCancelled(cancelled)
                }
            }

            try {
                for (frameIndex in 0 until totalFrames) {
                    checkCancelled(cancelled)
                    renderer.renderFrame(canvas, frameIndex * 1000L / fps, durationMs)
                    publisher.drawFrame(frame, frameIndex * 1_000_000_000L / fps)
                    drainVideo(false)
                    onProgress((frameIndex.toFloat() / totalFrames).coerceIn(0f, 1f))
                }
                encoder!!.signalEndOfInputStream()
                drainVideo(true)
            } finally {
                frame.recycle()
            }

            if (!muxerStarted) {
                throw IllegalStateException("The video encoder produced no frames")
            }
        } finally {
            runCatching { gl?.release() }
            runCatching { inputSurface?.release() }
            runCatching { encoder?.stop() }
            runCatching { encoder?.release() }
            runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
        }
    }
}

/**
 * EGL + GLES pipeline that uploads each rendered [Bitmap] as a texture and presents it on
 * the encoder input surface with an explicit presentation time, so the video timestamps
 * advance at media speed instead of wall-clock speed.
 */
private class GlFramePublisher(surface: Surface) {
    private val display: EGLDisplay
    private val context: EGLContext
    private val eglSurface: EGLSurface
    private val program: Int
    private val positionHandle: Int
    private val texCoordHandle: Int
    private val textureLocation: Int
    private val textureHandle: Int

    private val positionBuffer: FloatBuffer =
        floatBufferOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val texCoordBuffer: FloatBuffer =
        floatBufferOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)

    init {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        check(display != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }
        val version = IntArray(2)
        check(EGL14.eglInitialize(display, version, 0, version, 1)) { "eglInitialize failed" }

        val configAttributes =
            intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                EGLExt.EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
        val configs = arrayOfNulls<EGLConfig>(1)
        val numConfigs = IntArray(1)
        check(EGL14.eglChooseConfig(display, configAttributes, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
            "eglChooseConfig failed"
        }
        val contextAttributes = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
        context = EGL14.eglCreateContext(display, configs[0]!!, EGL14.EGL_NO_CONTEXT, contextAttributes, 0)
        checkContext()
        val surfaceAttributes = intArrayOf(EGL14.EGL_NONE)
        eglSurface = EGL14.eglCreateWindowSurface(display, configs[0]!!, surface, surfaceAttributes, 0)
        check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }
        check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }

        program = buildProgram()
        positionHandle = GLES20.glGetAttribLocation(program, "aPosition")
        texCoordHandle = GLES20.glGetAttribLocation(program, "aTexCoord")
        textureLocation = GLES20.glGetUniformLocation(program, "sTexture")

        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        textureHandle = textures[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureHandle)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    fun drawFrame(
        bitmap: Bitmap,
        presentationTimeNs: Long,
    ) {
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureHandle)
        GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)

        GLES20.glUseProgram(program)
        GLES20.glViewport(0, 0, VideoExportEngine.VIDEO_WIDTH, VideoExportEngine.VIDEO_HEIGHT)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glEnableVertexAttribArray(positionHandle)
        GLES20.glVertexAttribPointer(positionHandle, 2, GLES20.GL_FLOAT, false, 0, positionBuffer)
        GLES20.glEnableVertexAttribArray(texCoordHandle)
        GLES20.glVertexAttribPointer(texCoordHandle, 2, GLES20.GL_FLOAT, false, 0, texCoordBuffer)

        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1i(textureLocation, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        EGLExt.eglPresentationTimeANDROID(display, eglSurface, presentationTimeNs)
        EGL14.eglSwapBuffers(display, eglSurface)
        check(EGL14.eglGetError() == EGL14.EGL_SUCCESS) { "eglSwapBuffers failed" }
    }

    fun release() {
        if (eglSurface != EGL14.EGL_NO_SURFACE) {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(display, eglSurface)
        }
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
        EGL14.eglReleaseThread()
        EGL14.eglTerminate(display)
    }

    private fun checkContext() {
        check(context != EGL14.EGL_NO_CONTEXT && context != null) { "eglCreateContext failed" }
    }

    private fun buildProgram(): Int {
        val vertexSource =
            """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = aPosition;
                vTexCoord = aTexCoord;
            }
            """.trimIndent()
        val fragmentSource =
            """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D sTexture;
            void main() {
                gl_FragColor = texture2D(sTexture, vTexCoord);
            }
            """.trimIndent()

        val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, vertexSource)
        val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSource)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vertexShader)
        GLES20.glAttachShader(program, fragmentShader)
        GLES20.glLinkProgram(program)
        val linked = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0)
        GLES20.glDeleteShader(vertexShader)
        GLES20.glDeleteShader(fragmentShader)
        check(linked[0] == GLES20.GL_TRUE) { "Program link failed: " + GLES20.glGetProgramInfoLog(program) }
        return program
    }

    private fun compileShader(
        type: Int,
        source: String,
    ): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val compiled = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, compiled, 0)
        check(compiled[0] == GLES20.GL_TRUE) { "Shader compile failed: " + GLES20.glGetShaderInfoLog(shader) }
        return shader
    }

    private fun floatBufferOf(vararg values: Float): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(values)
                position(0)
            }
}
