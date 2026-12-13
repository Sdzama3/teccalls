package com.teccalls.recorder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.IBinder
import android.provider.CallLog
import androidx.core.app.NotificationCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Foreground service that records a phone call. The call-line flavor first tries
 * the device's call-audio sources (both sides, where the phone allows it) but
 * VERIFIES real sound is actually coming in: Android blocks call-line capture on
 * most phones since Android 10, letting a recorder "start" yet feeding it pure
 * silence. If a source turns out silent, it automatically falls back to the
 * microphone, so you get a real (audible) recording instead of an empty file.
 * On speakerphone the microphone captures both sides of the conversation.
 */
class CallRecordingService : Service() {

    @Volatile private var recorder: MediaRecorder? = null
    @Volatile private var currentFile: File? = null
    @Volatile private var usedSource: String = ""
    private val channelId = "teccalls-call"

    // One background thread handles start and stop in order, so they never race
    // and the system's onStartCommand returns immediately (no ANR).
    private val exec = Executors.newSingleThreadExecutor()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                try {
                    goForeground()
                } catch (e: Exception) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                exec.execute { doStart() }
            }
            ACTION_STOP -> exec.execute {
                doStop()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId, "Call recording", NotificationManager.IMPORTANCE_LOW
            )
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
        val n: Notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("TecCalls")
            .setContentText("Recording the call…")
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(1001, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1001, n)
        }
    }

    private fun recordingsDir(): File {
        val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun doStart() {
        if (recorder != null) return

        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val file = File(recordingsDir(), "call_$stamp.aac")
        currentFile = file

        // Call-line flavor tries call-audio sources (verified for real sound),
        // then falls back to the microphone. Mic flavor goes straight to the mic.
        val sources: List<Pair<Int, String>> = if (BuildConfig.USE_CALL_AUDIO) {
            listOf(
                MediaRecorder.AudioSource.VOICE_CALL to "callline",
                MediaRecorder.AudioSource.VOICE_COMMUNICATION to "voip",
                MediaRecorder.AudioSource.MIC to "mic"
            )
        } else {
            listOf(MediaRecorder.AudioSource.MIC to "mic")
        }

        for ((index, pair) in sources.withIndex()) {
            val (src, name) = pair
            val isLast = index == sources.size - 1
            val rec = buildRecorder(src, file) ?: continue
            // Trust the microphone (last option); for call-audio sources, make sure
            // sound is actually arriving before we commit to them.
            if (!isLast && !hasSignal(rec)) {
                try { rec.stop() } catch (_: Exception) {}
                try { rec.release() } catch (_: Exception) {}
                continue
            }
            recorder = rec
            usedSource = name
            return
        }
        // Nothing worked — nothing to keep.
        currentFile = null
    }

    private fun buildRecorder(src: Int, file: File): MediaRecorder? {
        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        return try {
            rec.setAudioSource(src)
            rec.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioEncodingBitRate(128000)
            rec.setAudioSamplingRate(44100)
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            rec.start()
            rec
        } catch (e: Exception) {
            try { rec.release() } catch (_: Exception) {}
            null
        }
    }

    /**
     * Samples the input level for ~1 second. Returns false if the source is
     * delivering silence (the tell-tale sign of a blocked call-audio line), so
     * the caller can fall back to a source that actually captures sound.
     */
    private fun hasSignal(rec: MediaRecorder): Boolean {
        return try {
            rec.maxAmplitude // first call just sets the baseline
            var peak = 0
            for (n in 0 until 7) {
                Thread.sleep(150)
                val a = try { rec.maxAmplitude } catch (e: Exception) { return true }
                if (a > peak) peak = a
            }
            peak > 250 // anything above the noise floor means real audio is arriving
        } catch (e: Exception) {
            true // if we can't measure, keep this source rather than lose the call
        }
    }

    private fun doStop() {
        val rec = recorder
        recorder = null
        if (rec != null) {
            try {
                rec.stop()
            } catch (e: Exception) {
                currentFile?.delete()
                currentFile = null
            }
            try { rec.release() } catch (_: Exception) {}
        }
        val f = currentFile
        currentFile = null
        if (f == null || !f.exists() || f.length() <= 0L) return

        val ctx = applicationContext
        // Rename the file to include the call's number + direction (+ which source
        // actually recorded it), then email + delete it if email is configured.
        val tagged = renameWithCallInfo(ctx, f)
        if (Prefs.emailConfigured(ctx)) {
            try {
                Backup.sendRecording(ctx, tagged)
                tagged.delete()
            } catch (e: Exception) {
                // keep it; the background worker will retry
            }
            BackupWorker.nudge(ctx)
        }
    }

    /** Reads the most recent call's number + direction and renames the file to include it. */
    private fun renameWithCallInfo(c: Context, f: File): File {
        var info = ""
        for (attempt in 0 until 6) {
            info = lastCallInfo(c)
            if (info.isNotEmpty()) break
            try { Thread.sleep(400) } catch (_: InterruptedException) {}
        }
        val src = if (usedSource.isNotEmpty()) "_$usedSource" else ""
        val stamp = f.name.removePrefix("call_").removeSuffix(".aac").removeSuffix(".m4a")
        val target = if (info.isEmpty()) {
            File(f.parentFile, "call_${stamp}${src}.aac")
        } else {
            File(f.parentFile, "call_${info}_${stamp}${src}.aac")
        }
        return if (f.renameTo(target)) target else f
    }

    private fun lastCallInfo(c: Context): String {
        return try {
            c.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE),
                null, null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cur ->
                if (cur.moveToFirst()) {
                    val number = cur.getString(0)?.let { sanitizeNumber(it) } ?: "unknown"
                    val dir = when (cur.getInt(1)) {
                        CallLog.Calls.INCOMING_TYPE -> "in"
                        CallLog.Calls.OUTGOING_TYPE -> "out"
                        CallLog.Calls.MISSED_TYPE -> "missed"
                        else -> "call"
                    }
                    "${dir}_$number"
                } else ""
            } ?: ""
        } catch (e: Exception) {
            "" // no READ_CALL_LOG permission, or the query failed
        }
    }

    private fun sanitizeNumber(number: String): String {
        val cleaned = number.filter { it.isDigit() || it == '+' }
        return if (cleaned.isEmpty()) "unknown" else cleaned
    }

    override fun onDestroy() {
        super.onDestroy()
        exec.execute { doStop() }
        exec.shutdown()
    }

    companion object {
        const val ACTION_START = "com.teccalls.recorder.START_CALL_REC"
        const val ACTION_STOP = "com.teccalls.recorder.STOP_CALL_REC"
    }
}
