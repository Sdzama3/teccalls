package com.teccalls.recorder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager

/**
 * Listens for phone-call state changes. When a call ends, it schedules TecCalls
 * to harvest the recording the phone's OWN call recorder just saved — emailing it
 * (both sides of the call) and deleting it to free space. The phone does the
 * recording; TecCalls does the delivery. Only acts if the user turned on
 * "Record automatically when there is a call."
 */
class CallReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        if (!Prefs.autoRecordCalls(context)) return

        val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
        if (state == TelephonyManager.EXTRA_STATE_IDLE) {
            // Call just ended — give the phone's recorder a moment to finish writing,
            // then email + delete the new recording when there's a connection.
            BackupWorker.harvestSoon(context)
        }
    }
}
