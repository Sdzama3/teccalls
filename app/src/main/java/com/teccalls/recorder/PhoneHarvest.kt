package com.teccalls.recorder

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File

/**
 * Harvests the recordings made by the phone's OWN built-in call recorder.
 *
 * On this phone those files land in /storage/emulated/0/Music/PhoneRecord/<number>/<time>.aac
 * (the built-in recorder captures BOTH sides of the call, which a third-party app
 * cannot). TecCalls simply emails each of those recordings and deletes it to free
 * space. Needs "All files access" (MANAGE_EXTERNAL_STORAGE) to read that folder.
 */
object PhoneHarvest {

    // Folders different phones use for built-in call recordings. The first is this
    // phone's (confirmed); the rest are common fallbacks on other Tecno/Android builds.
    private val BASE_DIRS = listOf(
        "Music/PhoneRecord",
        "Recordings/Call",
        "Recordings/Call Recordings",
        "PhoneRecord",
        "Sounds/CallRecord",
        "Call",
        "MIUI/sound_recorder/call_rec"
    )

    /** True if the app is allowed to read the shared storage where recordings live. */
    fun hasAccess(c: Context): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager()
        else true

    /** Every recording the phone's recorder has saved, across the known folders. */
    fun findFiles(): List<File> {
        val root = Environment.getExternalStorageDirectory() ?: return emptyList()
        val out = mutableListOf<File>()
        for (rel in BASE_DIRS) {
            val base = File(root, rel)
            if (base.isDirectory) collect(base, out, 0)
        }
        return out
    }

    private fun collect(dir: File, out: MutableList<File>, depth: Int) {
        if (depth > 4) return
        val kids = dir.listFiles() ?: return
        for (f in kids) {
            if (f.isDirectory) collect(f, out, depth + 1)
            else if (f.isFile && isAudio(f.name) && !f.name.startsWith(".")) out.add(f)
        }
    }

    private fun isAudio(name: String): Boolean {
        val l = name.lowercase()
        return l.endsWith(".aac") || l.endsWith(".m4a") || l.endsWith(".amr") ||
            l.endsWith(".mp3") || l.endsWith(".wav") || l.endsWith(".3gp") || l.endsWith(".ogg")
    }

    /**
     * Emails each recording the phone made (tagging it with the number from its
     * folder), then deletes it. Skips files still being written. Files that fail to
     * send are left in place and retried on the next run. Returns how many were sent.
     */
    @Synchronized
    fun sendAll(c: Context): Int {
        if (!Prefs.emailConfigured(c) || !hasAccess(c)) return 0
        val now = System.currentTimeMillis()
        var sent = 0
        for (f in findFiles()) {
            if (now - f.lastModified() < 20000) continue // still being written
            if (!f.exists() || f.length() <= 0L) continue
            val toSend = tagWithFolderNumber(f)
            try {
                Backup.sendRecording(c, toSend) // splits into parts if too big
                toSend.delete()
                sent++
            } catch (e: Exception) {
                // leave it; it will be retried later
            }
        }
        return sent
    }

    /** Renames a file to include the phone number taken from its parent folder name. */
    private fun tagWithFolderNumber(f: File): File {
        if (f.name.startsWith("call_")) return f
        val parent = f.parentFile ?: return f
        val number = parent.name.filter { it.isDigit() || it == '+' }
        if (number.isEmpty()) return f
        val target = File(parent, "call_${number}_${f.name}")
        return if (f.renameTo(target)) target else f
    }
}
