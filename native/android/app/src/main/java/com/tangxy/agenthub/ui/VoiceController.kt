package com.tangxy.agenthub.ui

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Build
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.File

/**
 * M10 Android microphone glue: MediaRecorder (MPEG_4/AAC → cache file → bytes) and a
 * MediaPlayer that plays a decoded TTS clip straight from memory. All decisions live in
 * `data/Audio.kt` (unit-tested); this file only wraps framework calls.
 */
class VoiceRecorder(private val context: Context) {
    private var recorder: MediaRecorder? = null
    private var outFile: File? = null

    val isRecording: Boolean get() = recorder != null

    /** Starts recording a new clip; false when the mic/encoder cannot start. */
    @Suppress("DEPRECATION")
    fun start(): Boolean {
        if (recorder != null) return true
        val file = try {
            File.createTempFile("voice-", ".m4a", context.cacheDir)
        } catch (e: Exception) {
            return false
        }
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) MediaRecorder(context) else MediaRecorder()
        return try {
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioSamplingRate(44100)
            rec.setAudioEncodingBitRate(96_000)
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            rec.start()
            recorder = rec
            outFile = file
            true
        } catch (e: Exception) {
            runCatching { rec.release() }
            runCatching { file.delete() }
            false
        }
    }

    /** Stops and returns the clip bytes (null when nothing usable was written or stop() failed). */
    fun stop(): ByteArray? {
        val rec = recorder ?: return null
        val file = outFile
        recorder = null
        outFile = null
        var ok = true
        try {
            rec.stop()
        } catch (e: Exception) {
            ok = false
        }
        runCatching { rec.reset() }
        runCatching { rec.release() }
        if (file == null) return null
        val bytes = if (ok) runCatching { file.readBytes() }.getOrNull() else null
        runCatching { file.delete() }
        return bytes?.takeIf { it.isNotEmpty() }
    }

    /** Stops without reading the clip (leaving the screen, app backgrounded, permission revoked). */
    fun cancel() {
        val rec = recorder ?: return
        val file = outFile
        recorder = null
        outFile = null
        runCatching { rec.stop() }
        runCatching { rec.reset() }
        runCatching { rec.release() }
        runCatching { file?.delete() }
    }
}

/** Plays a TTS clip from memory; at most one clip at a time. */
class VoicePlayer {
    private var player: MediaPlayer? = null

    val isActive: Boolean get() = player != null

    /** Starts [bytes]; replaces whatever was playing. False when the clip cannot be played. */
    fun play(bytes: ByteArray, onDone: () -> Unit, onError: () -> Unit): Boolean {
        stop()
        if (bytes.isEmpty()) return false
        val mp = MediaPlayer()
        return try {
            mp.setDataSource(ClipSource(bytes))
            mp.setOnCompletionListener { p ->
                if (player === p) player = null
                runCatching { p.release() }
                onDone()
            }
            mp.setOnErrorListener { p, _, _ ->
                if (player === p) player = null
                runCatching { p.release() }
                onError()
                true
            }
            mp.prepare()
            mp.start()
            player = mp
            true
        } catch (e: Exception) {
            runCatching { mp.release() }
            false
        }
    }

    fun stop() {
        val p = player ?: return
        player = null
        runCatching { if (p.isPlaying) p.stop() }
        runCatching { p.reset() }
        runCatching { p.release() }
    }

    private class ClipSource(private val bytes: ByteArray) : MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position < 0 || position >= bytes.size) return -1
            val n = minOf(size.toLong(), bytes.size - position).toInt()
            System.arraycopy(bytes, position.toInt(), buffer, offset, n)
            return n
        }

        override fun getSize(): Long = bytes.size.toLong()

        override fun close() = Unit
    }
}

/** RECORD_AUDIO permission checks + Chinese denial copy (first denial vs. permanent denial). */
object MicPermission {
    const val DENIED = "需要麦克风权限才能语音输入"
    const val PERMANENT = "麦克风权限已被禁用，请到系统设置 › 应用 › AgentHub › 权限中开启麦克风"

    fun has(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    /** True when the system will no longer show the permission dialog (denied permanently). */
    fun isPermanentlyDenied(context: Context): Boolean {
        val activity = context.findActivity() ?: return false
        return !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)
    }

    fun deniedMessage(context: Context): String =
        if (isPermanentlyDenied(context)) PERMANENT else DENIED
}

fun Context.findActivity(): Activity? {
    var current: Context = this
    while (current is ContextWrapper) {
        if (current is Activity) return current
        current = current.baseContext
    }
    return null
}
