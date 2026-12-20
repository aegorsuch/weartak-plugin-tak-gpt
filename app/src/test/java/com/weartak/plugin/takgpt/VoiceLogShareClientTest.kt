package com.weartak.plugin.takgpt

import android.app.PendingIntent
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.RemoteException
import android.os.SystemClock
import com.weartak.plugin.sdk.logshare.v1.IPluginLogShareHostV1
import com.weartak.plugin.sdk.logshare.v1.LogShareContractV1 as Contract
import com.weartak.plugin.sdk.logshare.v1.LogShareRequestV1
import com.weartak.plugin.sdk.logshare.v1.LogShareReviewV1
import com.weartak.plugin.sdk.logshare.v1.LogShareStatusV1
import com.weartak.plugin.sdk.logshare.v1.LogShareValidatorV1
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.validation.ContractValidationResult
import com.weartak.plugin.template.service.TemplatePluginRuntime
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceLogShareClientTest {
    private val base = RuntimeEnvironment.getApplication()
    private val directory = File(base.cacheDir, "log-share-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
    private val context: Context = object : ContextWrapper(base) {
        override fun getCacheDir(): File = directory
    }
    private val host = FakeHost()
    private val hostUid = 12345
    private val client = VoiceLogShareClient(host, base.packageName, hostUid)

    @After
    fun cleanUp() {
        TemplatePluginRuntime.resetForTests()
        check(directory.deleteRecursively())
    }

    @Test
    fun stagesBoundedUtf8AndDeletesTemporaryFile() {
        val result = client.stage(context, "hello \u00e9") { true }
        assertTrue(result is VoiceLogShareResult.Staged)
        assertEquals(1, host.stageCalls)
        assertEquals("hello \u00e9".toByteArray(Charsets.UTF_8).size.toLong(), host.request!!.payloadLengthBytes)
        assertEquals(host.request!!.requestId, (result as VoiceLogShareResult.Staged).requestId)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun cancelledOversizedAndUncertainRequestsAreNotRetried() {
        assertTrue(client.stage(context, "content") { false } is VoiceLogShareResult.Failed)
        assertTrue(client.stage(context, "a".repeat(Contract.MAX_LOG_BYTES.toInt() + 1)) { true } is VoiceLogShareResult.Failed)
        assertEquals(0, host.stageCalls)
        host.disconnectOnStage = true
        val result = client.stage(context, "content") { true } as VoiceLogShareResult.Failed
        assertTrue(result.message.contains("unknown"))
        assertEquals(1, host.stageCalls)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    @Config(sdk = [30])
    fun unsupportedPlatformDoesNotStageLogs() {
        assertTrue(client.stage(context, "content") { true } is VoiceLogShareResult.Failed)
        assertEquals(0, host.stageCalls)
        assertTrue(directory.listFiles()!!.isEmpty())
    }

    @Test
    fun rejectsMismatchedStatusAndUntrustedReview() {
        host.status = LogShareStatusV1("other", Contract.OK, Contract.RECEIVED)
        assertTrue(client.status("request") is VoiceLogShareResult.Failed)
        host.status = LogShareStatusV1("request", Contract.OK, Contract.RECEIVED)
        assertEquals(Contract.RECEIVED, (client.status("request") as VoiceLogShareResult.Status).state)
        host.review = LogShareReviewV1("request", Contract.OK)
        assertTrue(client.review("request") is VoiceLogShareResult.Failed)
        val pending = PendingIntent.getActivity(
            base, 1, Intent().setClassName(base.packageName, "${base.packageName}.Review"),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        )
        shadowOf(pending).setCreatorPackage(base.packageName)
        shadowOf(pending).setCreatorUid(hostUid)
        host.review = LogShareReviewV1("request", Contract.OK, pending, SystemClock.elapsedRealtime() + 10_000)
        val validation = LogShareValidatorV1.validateReview(
            host.review, "request", base.packageName, hostUid, SystemClock.elapsedRealtime(),
        )
        assertTrue(validation.toString(), validation is ContractValidationResult.Ok)
        assertTrue(client.review("request") is VoiceLogShareResult.Review)
        shadowOf(pending).setCreatorUid(hostUid + 1)
        assertTrue(client.review("request") is VoiceLogShareResult.Failed)
    }

    @Test
    fun removesOnlyStaleTemporaryLogFiles() {
        val stale = File(directory, "voice-log-share-stale.tmp").apply {
            writeText("sensitive")
            check(setLastModified(System.currentTimeMillis() - 600_000))
        }
        val current = File(directory, "voice-log-share-current.tmp").apply { writeText("active") }
        val other = File(directory, "unrelated.tmp").apply {
            writeText("unrelated")
            check(setLastModified(System.currentTimeMillis() - 600_000))
        }
        VoiceLogShareClient.cleanupStaleFiles(context)
        assertFalse(stale.exists())
        assertTrue(current.exists())
        assertTrue(other.exists())
    }

    @Test
    fun capabilityRequiresTrustedHostAndIsRevokedOnDetach() {
        val extras = Bundle().apply {
            putInt(Contract.EXTRA_VERSION, Contract.VERSION)
            putBinder(Contract.EXTRA_CONTROL, host)
        }
        val init = PluginInitParcel(base.packageName, base.applicationInfo.uid, "plugin", extras)
        TemplatePluginRuntime.attachHost(init, null, null, null)
        assertNull(TemplatePluginRuntime.voiceLogShareClient())
        TemplatePluginRuntime.attachHost(init, null, null, null, trustedHostIdentity = true)
        val attached = TemplatePluginRuntime.voiceLogShareClient()
        assertNotNull(attached)
        TemplatePluginRuntime.detachHost()
        assertNull(TemplatePluginRuntime.voiceLogShareClient())
        assertFalse(TemplatePluginRuntime.isCurrentVoiceLogShareClient(attached!!))
    }

    private class FakeHost : IPluginLogShareHostV1.Stub() {
        var stageCalls = 0
        var disconnectOnStage = false
        var request: LogShareRequestV1? = null
        var status = LogShareStatusV1("request", Contract.OK, Contract.STAGING)
        var review = LogShareReviewV1("request", Contract.NOT_READY)

        override fun stage(request: LogShareRequestV1, payload: ParcelFileDescriptor): Int {
            stageCalls++
            this.request = request
            if (disconnectOnStage) throw RemoteException("disconnected")
            return Contract.ACCEPTED
        }

        override fun getStatus(requestId: String): LogShareStatusV1 = status
        override fun getReview(requestId: String): LogShareReviewV1 = review
        override fun cancel(requestId: String): Int = Contract.OK
    }
}
