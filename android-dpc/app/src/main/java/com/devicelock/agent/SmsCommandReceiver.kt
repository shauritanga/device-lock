package com.devicelock.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import android.util.Log

/** Receives signed fallback commands sent over SMS when data/push delivery fails. */
class SmsCommandReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val pending = goAsync()
        Thread {
            try {
                val messages = Telephony.Sms.Intents.getMessagesFromIntent(intent)
                    ?: return@Thread
                // Carriers often split the command across PDUs; join before parsing.
                val body = messages.joinToString(separator = "") { it.displayMessageBody.orEmpty() }
                val command = extractCommand(body) ?: return@Thread
                val agent = AgentManager(context.applicationContext)
                val ok = try {
                    agent.handleSmsCommand(command)
                } catch (t: Throwable) {
                    Log.e(TAG, "SMS command crashed", t)
                    false
                }
                if (ok) {
                    runCatching { abortBroadcast() }
                } else {
                    Log.w(TAG, "SMS command ignored (bad signature, expired, or missing secret)")
                }
            } finally {
                pending.finish()
            }
        }.start()
    }

    companion object {
        private const val TAG = "DeviceLockSms"

        /**
         * Beem / the network may prefix branding or split lines. Find the signed
         * payload anywhere in the body and keep a single line.
         */
        fun extractCommand(body: String): String? {
            val idx = body.indexOf("DL1|")
            if (idx < 0) return null
            return body
                .substring(idx)
                .lineSequence()
                .firstOrNull()
                ?.trim()
                ?.takeIf { it.startsWith("DL1|") }
        }
    }
}
