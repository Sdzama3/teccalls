package com.teccalls.recorder

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.CallLog
import android.provider.Settings
import android.telephony.TelephonyManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var recorder: MediaRecorder? = null
    private var isRecording = false
    private var currentFile: File? = null
    private var recordingIsCall = false

    private lateinit var statusText: TextView
    private lateinit var recordButton: Button
    private lateinit var settingsButton: Button
    private lateinit var autoStartCheck: CheckBox
    private lateinit var listView: ListView

    private val files = mutableListOf<File>()
    private lateinit var adapter: ArrayAdapter<String>

    private val requestMic = 101
    private val channelId = "teccalls"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        statusText = findViewById(R.id.statusText)
        recordButton = findViewById(R.id.recordButton)
        settingsButton = findViewById(R.id.settingsButton)
        autoStartCheck = findViewById(R.id.autoStartCheck)
        listView = findViewById(R.id.listView)

        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        listView.adapter = adapter

        recordButton.setOnClickListener {
            if (isRecording) stopRecording() else startRecordingWithPermission()
        }
        settingsButton.setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        autoStartCheck.isChecked = Prefs.autoRecordCalls(this)
        autoStartCheck.setOnCheckedChangeListener { _, checked ->
            Prefs.setAutoRecordCalls(this, checked)
            if (checked) {
                // Make sure auto call-recording can actually fire: grab every
                // permission, allow all-files access (to read the phone's own
                // recordings), then stop the system freezing the app in background.
                ensureCallPermissions()
                requestAllFilesAccess()
                requestBatteryExemption()
                Toast.makeText(
                    this,
                    "Keep the phone's own 'Auto-record Calls' ON. Also lock TecCalls in Recents so it won't be closed.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
        listView.setOnItemClickListener { _, _, position, _ ->
            if (position < files.size) routeRecording(files[position], manual = true)
        }

        createNotificationChannel()
        refreshList()
    }

    override fun onResume() {
        super.onResume()
        // Ask once, on first launch, where recordings should go.
        if (!Prefs.isConfigured(this)) {
            startActivity(Intent(this, SettingsActivity::class.java))
        } else {
            statusText.text = Prefs.summary(this)
            retryLeftovers()
            // Keep clearing leftovers in the background whenever there's internet.
            if (Prefs.emailConfigured(this)) {
                BackupWorker.schedule(this)
                requestAllFilesAccess()   // needed to read the phone's own recordings
                harvestNow()              // email any the phone already recorded
            }
            // Request mic + phone + call-log up front, so recordings (auto OR
            // manual) can be tagged with the call's number.
            ensureCallPermissions()
            // Auto-record is on by default; keep the checkbox in step and make sure
            // the background permission is granted so harvesting can run on its own.
            autoStartCheck.isChecked = Prefs.autoRecordCalls(this)
            if (Prefs.autoRecordCalls(this)) requestBatteryExemption()
        }
    }

    /**
     * Asks for "All files access" so TecCalls can read the folder where the phone's
     * own call recorder saves recordings (e.g. Music/PhoneRecord). Opens the system
     * grant screen once; harmless if already granted.
     */
    private fun requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            try {
                startActivity(
                    Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                        .setData(Uri.parse("package:$packageName"))
                )
            } catch (e: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {}
            }
        }
    }

    /** Emails any recordings the phone's own recorder already saved, then clears them. */
    private fun harvestNow() {
        if (!Prefs.emailConfigured(this) || !PhoneHarvest.hasAccess(this)) return
        Thread {
            val n = try { PhoneHarvest.sendAll(applicationContext) } catch (e: Exception) { 0 }
            if (n > 0) runOnUiThread {
                refreshList()
                statusText.text = "Emailed $n call recording(s) from the phone; space freed"
            }
        }.start()
    }

    private fun ensureCallPermissions() {
        val needed = mutableListOf<String>()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.RECORD_AUDIO)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.READ_PHONE_STATE)
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CALL_LOG)
            != PackageManager.PERMISSION_GRANTED
        ) needed.add(Manifest.permission.READ_CALL_LOG)
        if (needed.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, needed.toTypedArray(), 103)
        }
    }

    /**
     * Asks the system to exempt the app from battery optimization. Without this,
     * aggressive phones (Tecno/Infinix/Xiaomi) freeze the app when it is closed,
     * so the "a call started" signal never reaches it and nothing records.
     * Opens the standard system dialog; falls back to the app's details page.
     */
    private fun requestBatteryExemption() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                    .setData(Uri.parse("package:$packageName"))
                startActivity(i)
            }
        } catch (e: Exception) {
            // Some phones block that dialog — open the app's settings page instead.
            try {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                        .setData(Uri.parse("package:$packageName"))
                )
            } catch (_: Exception) {}
        }
    }

    /**
     * Automatically re-sends any recordings still on the phone (e.g. a send that
     * failed earlier) and deletes each one as soon as it goes through — so you
     * never have to clear them by hand.
     */
    private fun retryLeftovers() {
        if (!Prefs.emailConfigured(this) || isRecording) return
        val leftovers = recordingsDir().listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".aac") || it.name.endsWith(".m4a")) }
            ?.sortedBy { it.lastModified() } ?: return
        if (leftovers.isEmpty()) return

        val to = Prefs.recipient(this)
        Thread {
            var sent = 0
            for (f in leftovers) {
                try {
                    Backup.sendRecording(applicationContext, f) // splits if too big
                    f.delete()
                    sent++
                } catch (e: Exception) {
                    // Still couldn't send — leave it and try again next time.
                }
            }
            if (sent > 0) runOnUiThread {
                refreshList()
                statusText.text = "Sent $sent pending recording(s); phone cleared"
                notifyUser("Pending recordings sent", "$sent emailed to $to and removed")
            }
        }.start()
    }

    private fun recordingsDir(): File {
        val dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: filesDir
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun refreshList() {
        files.clear()
        val own = recordingsDir().listFiles()
            ?.filter { it.isFile && (it.name.endsWith(".aac") || it.name.endsWith(".m4a")) }
            ?.toList() ?: emptyList()
        // Also show the recordings the phone's own call recorder has saved.
        val phone = try {
            if (PhoneHarvest.hasAccess(this)) PhoneHarvest.findFiles() else emptyList()
        } catch (e: Exception) {
            emptyList()
        }
        (own + phone).sortedByDescending { it.lastModified() }.let { files.addAll(it) }
        adapter.clear()
        adapter.addAll(files.map { it.name })
        adapter.notifyDataSetChanged()
    }

    private fun startRecordingWithPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(
                this, arrayOf(Manifest.permission.RECORD_AUDIO), requestMic
            )
        } else {
            startRecording()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == requestMic && grantResults.isNotEmpty()
            && grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            startRecording()
        } else if (requestCode == requestMic) {
            Toast.makeText(this, "Microphone permission is required to record.", Toast.LENGTH_LONG).show()
        }
    }

    private fun startRecording() {
        val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
        val file = File(recordingsDir(), "rec_$stamp.aac")
        currentFile = file
        recordingIsCall = isInCall() // only tag a number when this is a real call

        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(this)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }
        try {
            rec.apply {
                setAudioSource(MediaRecorder.AudioSource.MIC)
                setOutputFormat(MediaRecorder.OutputFormat.AAC_ADTS)
                setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                setAudioEncodingBitRate(128000)
                setAudioSamplingRate(44100)
                setOutputFile(file.absolutePath)
                prepare()
                start()
            }
            recorder = rec
            isRecording = true
            recordButton.text = "Stop"
            statusText.text = "Recording…"
        } catch (e: Exception) {
            rec.release()
            Toast.makeText(this, "Could not start recording: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun stopRecording() {
        var ok = true
        try {
            recorder?.stop()
        } catch (e: Exception) {
            ok = false
            Toast.makeText(this, "Recording was too short to save.", Toast.LENGTH_SHORT).show()
            currentFile?.delete()
            currentFile = null
        }
        recorder?.release()
        recorder = null
        isRecording = false
        recordButton.text = "Record"
        refreshList()

        if (ok) {
            val f = currentFile
            if (f != null && f.exists()) {
                statusText.text = "Saving…"
                Thread {
                    val tagged = if (recordingIsCall) tagWithCallNumber(f) else f
                    runOnUiThread {
                        refreshList()
                        routeRecording(tagged, manual = false)
                    }
                }.start()
            }
            // If email is on, also queue a background send in case we're offline now.
            if (Prefs.emailConfigured(this)) BackupWorker.nudge(this)
        }
    }

    /** True if the phone is on a call right now (so a recording is a call, not a memo). */
    private fun isInCall(): Boolean {
        return try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
            @Suppress("DEPRECATION")
            tm.callState != TelephonyManager.CALL_STATE_IDLE
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Renames a recording to include the most recent call's number + direction,
     * read from the call log (e.g. call_out_+265999257422_...). Works for
     * manual recordings too — tap Stop after the call ends for the right number.
     */
    private fun tagWithCallNumber(f: File): File {
        var info = ""
        for (attempt in 0 until 6) {
            info = lastCallInfo()
            if (info.isNotEmpty()) break
            try { Thread.sleep(400) } catch (_: InterruptedException) {}
        }
        if (info.isEmpty()) return f
        val stamp = f.name.removePrefix("rec_").removePrefix("call_").removeSuffix(".aac").removeSuffix(".m4a")
        val target = File(f.parentFile, "call_${info}_$stamp.aac")
        return if (f.renameTo(target)) target else f
    }

    private fun lastCallInfo(): String {
        return try {
            contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE),
                null, null,
                "${CallLog.Calls.DATE} DESC"
            )?.use { cur ->
                if (cur.moveToFirst()) {
                    val raw = cur.getString(0) ?: ""
                    val number = raw.filter { it.isDigit() || it == '+' }.ifEmpty { "unknown" }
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

    /** Applies the one-time choice automatically; manual = user tapped a list item. */
    private fun routeRecording(file: File, manual: Boolean) {
        when {
            Prefs.emailConfigured(this) -> emailInBackground(file)
            manual -> shareChooser(file) // let them email ad hoc even if default is phone
            else -> statusText.text = "Saved on phone: ${file.name}"
        }
    }

    private fun emailInBackground(file: File) {
        val to = Prefs.recipient(this)
        statusText.text = "Emailing ${file.name}…"
        Thread {
            try {
                Backup.sendRecording(applicationContext, file) // splits if too big
                val removed = file.delete() // free up phone space once it's safely sent
                runOnUiThread {
                    statusText.text =
                        if (removed) "Emailed to $to — removed from phone" else "Emailed to $to"
                    notifyUser("Recording emailed", "${file.name} → $to")
                    refreshList()
                }
            } catch (e: Exception) {
                // Sending failed — keep the file on the phone so it is never lost.
                // Show the full reason on screen so it can be read/screenshotted.
                val reason = (e.message ?: e.toString()).take(300)
                runOnUiThread {
                    statusText.text = "Email failed — kept on phone.\nReason: $reason"
                    notifyUser("Email failed — kept on phone", reason)
                }
            }
        }.start()
    }

    private fun shareChooser(file: File) {
        val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/aac"
            putExtra(Intent.EXTRA_SUBJECT, "Recording: ${file.name}")
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Send recording to…"))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(channelId, "TecCalls", NotificationManager.IMPORTANCE_LOW)
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(ch)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 102)
        }
    }

    private fun notifyUser(title: String, text: String) {
        val n = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(text)
            .setAutoCancel(true)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .notify(System.currentTimeMillis().toInt(), n)
    }

    override fun onStop() {
        super.onStop()
        if (isRecording) stopRecording()
    }
}
