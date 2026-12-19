package com.weartak.plugin.takgpt

import android.app.PendingIntent
import android.content.Context
import android.os.Build
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import com.weartak.plugin.sdk.logshare.v1.IPluginLogShareHostV1
import com.weartak.plugin.sdk.logshare.v1.LogShareContractV1 as Contract
import com.weartak.plugin.sdk.logshare.v1.LogShareRequestV1
import com.weartak.plugin.sdk.logshare.v1.LogShareValidatorV1
import com.weartak.plugin.sdk.validation.ContractValidationResult
import java.io.IOException
import java.io.File
import java.util.UUID

internal sealed class VoiceLogShareResult {
    data class Staged(val requestId: String) : VoiceLogShareResult()
    data class Status(val state: Int) : VoiceLogShareResult()
    data class Review(val intent: PendingIntent, val expiresAt: Long) : VoiceLogShareResult() {
        override fun toString(): String = "Review(capability=[redacted])"
    }
    data class Failed(val message: String) : VoiceLogShareResult()
}

internal class VoiceLogShareClient(
    private val host: IPluginLogShareHostV1,
    private val hostPackage: String,
    private val hostUid: Int,
) {
    fun stage(context: Context, text: String, canContinue: () -> Boolean): VoiceLogShareResult {
        if (Build.VERSION.SDK_INT < Contract.MIN_REVIEW_API) {
            return VoiceLogShareResult.Failed("Contact log sharing requires Android 12 or later.")
        }
        cleanupStaleFiles(context)
        val bytes = text.toByteArray(Charsets.UTF_8)
        if (bytes.isEmpty() || bytes.size.toLong() > Contract.MAX_LOG_BYTES) {
            return VoiceLogShareResult.Failed("Voice log exceeds the supported size.")
        }
        val request = LogShareRequestV1(UUID.randomUUID().toString(), bytes.size.toLong())
        if (LogShareValidatorV1.validateRequest(request) is ContractValidationResult.Err) {
            return VoiceLogShareResult.Failed("Voice log request is invalid.")
        }
        var file: File? = null
        try {
            file = File.createTempFile(FILE_PREFIX, ".tmp", context.cacheDir)
            file.outputStream().use { it.write(bytes) }
            if (!canContinue()) return VoiceLogShareResult.Failed("Log sharing cancelled before staging.")
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                val code = try {
                    host.stage(request, descriptor)
                } catch (_: RemoteException) {
                    return VoiceLogShareResult.Failed("WearTAK connection failed; staging outcome is unknown. Do not retry automatically.")
                }
                return if (code == Contract.ACCEPTED) {
                    VoiceLogShareResult.Staged(request.requestId)
                } else {
                    VoiceLogShareResult.Failed("WearTAK could not stage the log (code $code).")
                }
            }
        } catch (_: IOException) {
            return VoiceLogShareResult.Failed("Could not prepare the private voice log.")
        } catch (_: SecurityException) {
            return VoiceLogShareResult.Failed("Voice log sharing is not authorized.")
        } finally {
            if (file != null && file.exists() && !file.delete()) {
                Log.e("VoiceLogShareClient", "Could not delete temporary voice log")
            }
        }
    }

    fun status(requestId: String): VoiceLogShareResult {
        val status = try {
            host.getStatus(requestId)
        } catch (_: RemoteException) {
            return VoiceLogShareResult.Failed("WearTAK disconnected; delivery status is unknown.")
        } catch (_: SecurityException) {
            return VoiceLogShareResult.Failed("WearTAK denied access to the log-sharing request.")
        }
        if (LogShareValidatorV1.validateStatus(status, requestId) is ContractValidationResult.Err) {
            return VoiceLogShareResult.Failed("WearTAK returned an invalid log-sharing status; delivery is unknown.")
        }
        if (status.code != Contract.OK) {
            return VoiceLogShareResult.Failed("Log-sharing status unavailable (code ${status.code}); delivery is unknown.")
        }
        return VoiceLogShareResult.Status(status.state)
    }

    fun review(requestId: String): VoiceLogShareResult {
        val review = try {
            host.getReview(requestId)
        } catch (_: RemoteException) {
            return VoiceLogShareResult.Failed("WearTAK review is unavailable.")
        } catch (_: SecurityException) {
            return VoiceLogShareResult.Failed("WearTAK denied log review.")
        }
        if (LogShareValidatorV1.validateReview(
                review, requestId, hostPackage, hostUid, SystemClock.elapsedRealtime(),
            ) is ContractValidationResult.Err
        ) {
            return VoiceLogShareResult.Failed("WearTAK returned an invalid log-review request.")
        }
        if (review.code != Contract.OK) {
            return VoiceLogShareResult.Failed("WearTAK log review is unavailable (code ${review.code}).")
        }
        return VoiceLogShareResult.Review(requireNotNull(review.reviewIntent), review.expiresAtElapsedRealtimeMillis)
    }

    fun cancel(requestId: String): Int = try {
        host.cancel(requestId)
    } catch (_: RemoteException) {
        Contract.UNAVAILABLE
    } catch (_: SecurityException) {
        Contract.UNAUTHORIZED
    }

    companion object {
        private const val FILE_PREFIX = "voice-log-share-"
        private const val STALE_FILE_AGE_MS = 5 * 60 * 1000L

        fun cleanupStaleFiles(context: Context) {
            val files = context.cacheDir.listFiles() ?: run {
                Log.e("VoiceLogShareClient", "Could not inspect temporary voice logs")
                return
            }
            val cutoff = System.currentTimeMillis() - STALE_FILE_AGE_MS
            files.filter { it.name.startsWith(FILE_PREFIX) && it.name.endsWith(".tmp") && it.lastModified() < cutoff }
                .forEach {
                    if (!it.delete()) Log.e("VoiceLogShareClient", "Could not delete stale temporary voice log")
                }
        }
    }
}
