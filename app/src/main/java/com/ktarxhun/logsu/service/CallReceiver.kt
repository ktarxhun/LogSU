package com.ktarxhun.logsu.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log
import com.ktarxhun.logsu.data.model.CallType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

class CallReceiver : BroadcastReceiver() {
    companion object {
        private const val TAG = "CallReceiver"
        private const val PREFS_NAME = "call_receiver_state"
        private const val KEY_LAST_STATE = "last_state"
        private const val KEY_SAVED_NUMBER = "saved_number"
        private const val KEY_IS_INCOMING = "is_incoming"
        private const val KEY_SAVED_AT = "saved_at"

        /** Calma durumu 2 dakikadan uzunsa artik gecersiz sayilir. */
        private const val STALE_RINGING_MS = 120_000L
        /** Aktif arama (OFFHOOK) cok uzun surebilir; yalnizca 4 saati asmissa bayat sayilir. */
        private const val STALE_OFFHOOK_MS = 4L * 60L * 60L * 1000L

        private val stateLock = Any()

        private val serialExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "CallReceiver-serial").apply { isDaemon = true }
        }
        private val receiverScope = CoroutineScope(SupervisorJob() + serialExecutor.asCoroutineDispatcher())

        @Volatile
        private var lastState = TelephonyManager.EXTRA_STATE_IDLE
        @Volatile
        private var savedNumber: String? = null
        @Volatile
        private var isIncoming = false
        @Volatile
        private var stateLoaded = false

        fun resetStateIfStale(context: Context) {
            synchronized(stateLock) {
                val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
                val callIdle = runCatching {
                    @Suppress("DEPRECATION")
                    tm == null || tm.callState == TelephonyManager.CALL_STATE_IDLE
                }.getOrDefault(true)
                if (!callIdle) return

                val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                val savedState = prefs.getString(KEY_LAST_STATE, TelephonyManager.EXTRA_STATE_IDLE)
                val savedAt = prefs.getLong(KEY_SAVED_AT, 0L)
                val maxAge = if (savedState == TelephonyManager.EXTRA_STATE_OFFHOOK) STALE_OFFHOOK_MS else STALE_RINGING_MS
                if (savedAt > 0L && (System.currentTimeMillis() - savedAt > maxAge || savedState != TelephonyManager.EXTRA_STATE_IDLE)) {
                    prefs.edit().clear().apply()
                    lastState = TelephonyManager.EXTRA_STATE_IDLE
                    savedNumber = null
                    isIncoming = false
                    stateLoaded = false
                    Log.i(TAG, "Surec baslangicinda eski arama durumu temizlendi (onceki=$savedState)")
                }
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return

        val stateStr = intent.getStringExtra(TelephonyManager.EXTRA_STATE) ?: return
        val incomingNumber = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)

        val appCtx = context.applicationContext
        val pendingResult = goAsync()
        receiverScope.launch {
            try {
                processPhoneState(appCtx, stateStr, incomingNumber)
            } catch (e: Exception) {
                Log.e(TAG, "CallReceiver isleme hatasi", e)
            } finally {
                pendingResult.finish()
            }
        }
    }

    private fun processPhoneState(context: Context, stateStr: String, incomingNumber: String?) {
        var shouldStart = false
        var shouldStop = false
        var isNumberUpdateOnly = false
        var callTypeForAction = CallType.INCOMING_GSM
        var numberForAction = "Bilinmeyen"

        synchronized(stateLock) {
            restoreStateIfNeeded(context)
            val previousState = lastState

            if (!incomingNumber.isNullOrBlank()) {
                savedNumber = incomingNumber
            }

            if (stateStr == lastState) {
                if (stateStr == TelephonyManager.EXTRA_STATE_OFFHOOK && !incomingNumber.isNullOrBlank()) {
                    isNumberUpdateOnly = true
                    callTypeForAction = if (isIncoming) CallType.INCOMING_GSM else CallType.OUTGOING_GSM
                    numberForAction = incomingNumber
                } else if (stateStr == TelephonyManager.EXTRA_STATE_IDLE && CallMonitorService.isCallRecordingActive) {
                    shouldStop = true
                }
            } else {
                when (stateStr) {
                    TelephonyManager.EXTRA_STATE_RINGING -> {
                        isIncoming = true
                    }
                    TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                        shouldStart = true
                        callTypeForAction = if (isIncoming) CallType.INCOMING_GSM else CallType.OUTGOING_GSM
                        numberForAction = savedNumber ?: "Bilinmeyen"
                    }
                    TelephonyManager.EXTRA_STATE_IDLE -> {
                        // Yalnizca cevaplanmis (OFFHOOK) arama bittiginde veya kayit aktifse durdur;
                        // cevapsiz/reddedilen (RINGING -> IDLE) aramada servis/root kabugu gereksiz tetiklenmez.
                        shouldStop = previousState == TelephonyManager.EXTRA_STATE_OFFHOOK ||
                            CallMonitorService.isCallRecordingActive
                        isIncoming = false
                        savedNumber = null
                    }
                }
                lastState = stateStr
            }

            persistState(context)
        }

        when {
            isNumberUpdateOnly -> {
                if (!CallMonitorService.updateActiveCallNumber(numberForAction)) {
                    Log.i(TAG, "OFFHOOK numara guncellemesi servis uzerinden iletiliyor: $numberForAction")
                    CallMonitorService.startCall(context, numberForAction, callTypeForAction)
                }
            }
            shouldStart -> {
                Log.i(TAG, "Arama basladi (OFFHOOK): $numberForAction, Tur: $callTypeForAction")
                CallMonitorService.startCall(context, numberForAction, callTypeForAction)
            }
            shouldStop -> {
                Log.i(TAG, "Arama sonlandi (IDLE)")
                CallMonitorService.stopCall(context)
            }
            stateStr == TelephonyManager.EXTRA_STATE_RINGING -> {
                Log.d(TAG, "Telefon caliyor: $savedNumber")
            }
        }
    }

    private fun restoreStateIfNeeded(context: Context) {
        if (stateLoaded) return
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedState = prefs.getString(KEY_LAST_STATE, TelephonyManager.EXTRA_STATE_IDLE)
            ?: TelephonyManager.EXTRA_STATE_IDLE
        val savedAt = prefs.getLong(KEY_SAVED_AT, 0L)
        val maxAge = if (savedState == TelephonyManager.EXTRA_STATE_OFFHOOK) STALE_OFFHOOK_MS else STALE_RINGING_MS
        if (savedAt > 0L && System.currentTimeMillis() - savedAt > maxAge && !CallMonitorService.isCallRecordingActive) {
            prefs.edit().clear().apply()
            lastState = TelephonyManager.EXTRA_STATE_IDLE
            savedNumber = null
            isIncoming = false
            stateLoaded = true
            Log.i(TAG, "Eski arama durumu temizlendi (yas siniri asildi)")
            return
        }
        lastState = savedState
        savedNumber = prefs.getString(KEY_SAVED_NUMBER, null)
        isIncoming = prefs.getBoolean(KEY_IS_INCOMING, false)
        stateLoaded = true
        if (lastState != TelephonyManager.EXTRA_STATE_IDLE || savedNumber != null) {
            Log.i(TAG, "Onceki arama durumu geri yuklendi: state=$lastState, numara=$savedNumber, gelen=$isIncoming")
        }
    }

    private fun persistState(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_STATE, lastState)
            .putString(KEY_SAVED_NUMBER, savedNumber)
            .putBoolean(KEY_IS_INCOMING, isIncoming)
            .putLong(KEY_SAVED_AT, System.currentTimeMillis())
            .apply()
    }
}
