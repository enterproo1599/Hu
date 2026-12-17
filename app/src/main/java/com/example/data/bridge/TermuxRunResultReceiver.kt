package com.example.data.bridge

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.ConcurrentHashMap

data class TermuxPendingResultPayload(
    val stdout: String,
    val stderr: String,
    val exitCode: Int,
    val errorCode: Int,
    val errorMessage: String?
)

/**
 * Receives PendingIntent result callbacks from `com.termux.RUN_COMMAND`
 * and resolves awaiting `CompletableDeferred` execution handles (P7).
 */
class TermuxRunResultReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context?, intent: Intent?) {
        val cid = intent?.getStringExtra(EXTRA_CORRELATION_ID) ?: return
        val resultBundle = intent.getBundleExtra("result")
        val stdout = resultBundle?.getString("stdout")
            ?: intent.getStringExtra("stdout")
            ?: ""
        val stderr = resultBundle?.getString("stderr")
            ?: intent.getStringExtra("stderr")
            ?: ""
        val exitCode = resultBundle?.getInt("exitCode", -1)
            ?: intent.getIntExtra("exitCode", -1)
        val errCode = resultBundle?.getInt("err", 0)
            ?: intent.getIntExtra("err", 0)
        val errMsg = resultBundle?.getString("errmsg")
            ?: intent.getStringExtra("errmsg")

        pendingCallbacks.remove(cid)?.complete(
            TermuxPendingResultPayload(
                stdout = stdout,
                stderr = stderr,
                exitCode = exitCode,
                errorCode = errCode,
                errorMessage = errMsg
            )
        )
    }

    companion object {
        const val ACTION_TERMUX_RESULT = "com.example.ACTION_TERMUX_RUN_RESULT"
        const val EXTRA_CORRELATION_ID = "ai_company_termux_cid"

        private val pendingCallbacks = ConcurrentHashMap<String, CompletableDeferred<TermuxPendingResultPayload>>()

        fun registerPending(correlationId: String): CompletableDeferred<TermuxPendingResultPayload> {
            val deferred = CompletableDeferred<TermuxPendingResultPayload>()
            pendingCallbacks[correlationId] = deferred
            return deferred
        }

        fun cancelPending(correlationId: String) {
            pendingCallbacks.remove(correlationId)
        }
    }
}
