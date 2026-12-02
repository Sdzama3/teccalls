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

/**
 * Foreground service that records a phone call. It tries the device's
 * call-audio source first (captures BOTH sides on phones that still allow it),
 * and falls back to the microphone when Android blocks it. On stop it emails
 * the recording (if configured) and deletes it, like the rest of the app.
 */
class CallRecordingService : Service() {

    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null
    private val channelId = "teccalls-call"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_STOP -> {
                stopRecording()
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

    private fun startRecording() {
        if (recorder != null) return
        try {
            goForeground()
        } catch (e: Exception) {
            // If we can't go foreground we can't legally record; give up quietly.
            stopSelf()
            return
        }

        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val file = File(recordingsDir(), "call_$stamp.aac")
        currentFile = file

        // Call-line flavor tries the call-audio sources (both sides where the
        // phone allows it); mic flavor records straight from the microphone.
        val sources = if (BuildConfig.USE_CALL_AUDIO) {
            intArrayOf(
                MediaRecorder.AudioSource.VOICE_CALL,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC
            )
        } else {
            intArrayOf(MediaRecorder.AudioSource.MIC)
        }
        for (src in sources) {
            val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(this)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            try {
                rec.setAudioSource(src)
                rec.setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
                rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                rec.setAudioEncodingBitRate(128000)
                rec.setAudioSamplingRate(44100)
                rec.setOutputFile(file.absolutePath)
                rec.prepare()
                rec.start()
                recorder = rec
                return
            } catch (e: Exception) {
                try { rec.release() } catch (_: Exception) {}
            }
        }
        // Nothing worked — nothing to keep.
        currentFile = null
    }

    private fun stopRecording() {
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
        val emailOn = Prefs.emailConfigured(ctx)
        Thread {
            // Rename the file to include the call's number + direction, then send it.
            val tagged = renameWithCallInfo(ctx, f)
            if (emailOn) {
                try {
                    Backup.sendRecording(ctx, tagged)
                    tagged.delete()
                } catch (e: Exception) {
                    // keep it; the background worker will retry
                }
            }
        }.start()
        if (emailOn) BackupWorker.nudge(this)
    }

    /** Reads the most recent call's number + direction and renames the file to include it. */
    private fun renameWithCallInfo(c: Context, f: File): File {
        var info = ""
        for (attempt in 0 until 6) {
            info = lastCallInfo(c)
            if (info.isNotEmpty()) break
            try { Thread.sleep(400) } catch (_: InterruptedException) {}
        }
        if (info.isEmpty()) return f
        val stamp = f.name.removePrefix("call_").removeSuffix(".aac").removeSuffix(".m4a")
        val target = File(f.parentFile, "call_${info}_$stamp.aac")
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
        if (recorder != null) stopRecording()
    }

    companion object {
        const val ACTION_START = "com.teccalls.recorder.START_CALL_REC"
        const val ACTION_STOP = "com.teccalls.recorder.STOP_CALL_REC"
    }
}
