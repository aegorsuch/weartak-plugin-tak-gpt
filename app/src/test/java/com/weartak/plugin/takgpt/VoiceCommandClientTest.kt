package com.weartak.plugin.takgpt

import android.app.PendingIntent
import android.content.Intent
import android.os.Process
import android.os.SystemClock
import com.weartak.plugin.sdk.commands.confirmation.v1.IVoiceCommandConfirmationHostV1
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandConfirmationContractV1
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandConfirmationLaunchV1
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandPolicyV1
import com.weartak.plugin.sdk.commands.v1.IVoiceCommandHostV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandArgumentSpecV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandCatalogV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandContractV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandRequestV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandResultV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandV1
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class VoiceCommandClientTest {
    @Test
    fun pluginOpenCatalogEntryRetainsSourceForVoiceMatching() {
        val entry = command("plugin.open.${"a".repeat(64)}").copy(
            source = VoiceCommandContractV1.SOURCE_PLUGIN,
            sourcePluginId = "com.weartak.plugin.sextant.dev",
            label = "Open Sextant Dev",
            outputs = emptyList(),
        )
        val spec = VoiceCommandCatalogSnapshot("rev-1", listOf(entry)).localSpecs().single()

        assertEquals(VoiceCommandSelection.Selected(spec), VoiceCommandInputParser.select("open sextant dev", listOf(spec)))
    }

    @Test
    fun loadCatalogCollectsAllPagesFromOneRevision() {
        val commands = listOf(command("first"), command("second"))
        val host = FakeHost(
            catalog = { cursor ->
                if (cursor == null) {
                    VoiceCommandCatalogV1(
                        code = VoiceCommandContractV1.OK,
                        revision = "rev-1",
                        commands = listOf(commands[0]),
                        nextCursor = "page-2",
                    )
                } else {
                    VoiceCommandCatalogV1(
                        code = VoiceCommandContractV1.OK,
                        revision = "rev-1",
                        commands = listOf(commands[1]),
                    )
                }
            },
        )

        val result = client(host).loadCatalog()

        assertTrue(result is VoiceCommandCatalogLoad.Ready)
        assertEquals(
            listOf("first", "second"),
            (result as VoiceCommandCatalogLoad.Ready).snapshot.commands.map { it.commandId },
        )
    }

    @Test
    fun loadCatalogRejectsDuplicateIdsAcrossPages() {
        val command = command("duplicate")
        val host = FakeHost(
            catalog = { cursor ->
                VoiceCommandCatalogV1(
                    code = VoiceCommandContractV1.OK,
                    revision = "rev-1",
                    commands = listOf(command),
                    nextCursor = if (cursor == null) "page-2" else null,
                )
            },
        )

        val result = client(host).loadCatalog()

        assertTrue(result is VoiceCommandCatalogLoad.Failed)
    }

    @Test
    fun invokeDoesNotRepeatAfterUnknownOutcome() {
        var invocations = 0
        val command = command("query").copy(readOnly = true)
        val host = FakeHost(
            catalog = {
                VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1")
            },
            invocation = {
                invocations += 1
                VoiceCommandResultV1(
                    requestId = it.requestId,
                    commandId = it.commandId,
                    code = VoiceCommandContractV1.OUTCOME_UNKNOWN,
                )
            },
        )
        val client = client(host)

        val first = client.invoke(request("req-1", "query"), command)
        val second = client.invoke(request("req-2", "query"), command)

        assertTrue(first is VoiceCommandInvocation.Completed)
        assertTrue(second is VoiceCommandInvocation.Failed)
        assertEquals(1, invocations)
    }

    @Test
    fun invokeRejectsCommandMismatchBeforeCallingHost() {
        var invocations = 0
        val host = FakeHost(
            catalog = {
                VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1")
            },
            invocation = {
                invocations += 1
                VoiceCommandResultV1(
                    requestId = it.requestId,
                    commandId = it.commandId,
                    code = VoiceCommandContractV1.FAILED,
                )
            },
        )

        val result = client(host).invoke(
            request("req-1", "other-command"),
            command("query"),
        )

        assertTrue(result is VoiceCommandInvocation.Failed)
        assertEquals(0, invocations)
    }

    private fun command(id: String) = VoiceCommandV1(
        commandId = id,
        source = VoiceCommandContractV1.SOURCE_BUILT_IN,
        sourcePluginId = null,
        sourceLabel = "WearTAK",
        label = "Query",
        outputs = listOf(
            VoiceCommandArgumentSpecV1(
                name = "status",
                label = "Status",
                type = VoiceCommandContractV1.TYPE_STRING,
                required = true,
            ),
        ),
    )

    private fun request(requestId: String, commandId: String) = VoiceCommandRequestV1(
        requestId = requestId,
        catalogRevision = "rev-1",
        commandId = commandId,
    )

    @Test
    fun failedOptInNeverFetchesCatalogOrInvokesLegacyHost() {
        var catalogCalls = 0
        var invokeCalls = 0
        val host = FakeHost(
            catalog = {
                catalogCalls++
                VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1")
            },
            invocation = {
                invokeCalls++
                VoiceCommandResultV1(it.requestId, it.commandId, VoiceCommandContractV1.FAILED)
            },
        )
        val client = client(host, FakeConfirmation(enableCode = VoiceCommandConfirmationContractV1.UNSUPPORTED))

        assertTrue(client.loadCatalog() is VoiceCommandCatalogLoad.Failed)
        assertTrue(client.invoke(request("req-1", "query"), command("query")) is VoiceCommandInvocation.Failed)
        assertEquals(0, catalogCalls)
        assertEquals(0, invokeCalls)
    }

    @Test
    @Config(sdk = [30])
    fun unsupportedPlatformDoesNotInvokeLegacyHost() {
        var catalogCalls = 0
        val host = FakeHost(catalog = {
            catalogCalls++
            VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1")
        })

        assertTrue(client(host).loadCatalog() is VoiceCommandCatalogLoad.Failed)
        assertEquals(0, catalogCalls)
    }

    @Test
    fun enablesContextBeforeCatalogAndInvocation() {
        var enabled = false
        var enableCalls = 0
        val cmd = command("query")
        val host = FakeHost(
            catalog = {
                assertTrue(enabled)
                VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1", commands = listOf(cmd))
            },
            invocation = {
                assertTrue(enabled)
                VoiceCommandResultV1(it.requestId, it.commandId, VoiceCommandContractV1.FAILED)
            },
        )
        val confirmation = FakeConfirmation(onEnable = { enabled = true; enableCalls++ })
        val client = client(host, confirmation)

        assertTrue(client.loadCatalog() is VoiceCommandCatalogLoad.Ready)
        assertTrue(client.invoke(request("req-1", "query"), cmd) is VoiceCommandInvocation.Completed)
        assertEquals(1, enableCalls)
    }

    @Test
    fun inactiveHostIsRetriedBeforeCatalogAccess() {
        var attempts = 0
        var catalogCalls = 0
        val host = FakeHost(catalog = {
            catalogCalls++
            VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1")
        })
        val confirmation = FakeConfirmation(enableResult = {
            attempts++
            if (attempts < 3) VoiceCommandConfirmationContractV1.INACTIVE
            else VoiceCommandConfirmationContractV1.OK
        })

        assertTrue(client(host, confirmation).loadCatalog() is VoiceCommandCatalogLoad.Ready)
        assertEquals(3, attempts)
        assertEquals(1, catalogCalls)
    }

    @Test
    fun retriesStopWhenForegroundOrBindingIsLost() {
        var active = true
        var attempts = 0
        var catalogCalls = 0
        val host = FakeHost(catalog = {
            catalogCalls++
            VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1")
        })
        val confirmation = FakeConfirmation(enableResult = {
            attempts++
            active = false
            VoiceCommandConfirmationContractV1.INACTIVE
        })

        assertTrue(client(host, confirmation).loadCatalog { active } is VoiceCommandCatalogLoad.Failed)
        assertEquals(1, attempts)
        assertEquals(0, catalogCalls)
    }

    @Test
    fun contradictoryPolicyBlocksInvocation() {
        var invokeCalls = 0
        val host = FakeHost(
            catalog = { VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1") },
            invocation = {
                invokeCalls++
                VoiceCommandResultV1(it.requestId, it.commandId, VoiceCommandContractV1.FAILED)
            },
        )
        val confirmation = FakeConfirmation(risk = VoiceCommandConfirmationContractV1.RISK_ALERT)

        val result = client(host, confirmation).invoke(request("req-1", "query"), command("query"))

        assertTrue(result is VoiceCommandInvocation.Failed)
        assertEquals(0, invokeCalls)
    }

    @Test
    fun unclassifiedCommandIsNotListedOrInvoked() {
        var invocations = 0
        val cmd = command("unknown")
        val host = FakeHost(
            catalog = {
                VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1", commands = listOf(cmd))
            },
            invocation = {
                invocations++
                VoiceCommandResultV1(it.requestId, it.commandId, VoiceCommandContractV1.FAILED)
            },
        )
        val confirmation = FakeConfirmation(
            policyCode = VoiceCommandConfirmationContractV1.UNCLASSIFIED,
            risk = VoiceCommandConfirmationContractV1.RISK_UNCLASSIFIED,
        )
        val client = client(host, confirmation)
        val catalog = client.loadCatalog()

        assertTrue(catalog is VoiceCommandCatalogLoad.Ready)
        assertTrue((catalog as VoiceCommandCatalogLoad.Ready).snapshot.commands.isEmpty())
        assertTrue(client.invoke(request("req-1", "unknown"), cmd) is VoiceCommandInvocation.Failed)
        assertEquals(0, invocations)
    }

    @Test
    fun confirmationUsesOnlyMatchingUnexpiredHostCapability() {
        val context = RuntimeEnvironment.getApplication()
        val token = PendingIntent.getActivity(
            context, 17, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        ).apply {
            shadowOf(this).setCreatorPackage(context.packageName)
            shadowOf(this).setCreatorUid(Process.myUid())
        }
        val host = FakeHost(
            catalog = { VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1") },
            invocation = {
                VoiceCommandResultV1(it.requestId, it.commandId, VoiceCommandContractV1.CONFIRMATION_REQUIRED)
            },
        )
        val confirmation = FakeConfirmation(
            risk = VoiceCommandConfirmationContractV1.RISK_ALERT,
            launch = { id ->
                VoiceCommandConfirmationLaunchV1(
                    id, VoiceCommandConfirmationContractV1.OK, "alert", token,
                    SystemClock.elapsedRealtime() + 30_000,
                )
            },
        )
        val command = command("alert").copy(confirmationRequired = true)
        val request = request("req-alert", "alert")

        val valid = VoiceCommandClient(host, confirmation, context.packageName, Process.myUid())
            .invoke(request, command)
        val wrongCreator = VoiceCommandClient(host, confirmation, "wrong.package", Process.myUid())
            .invoke(request, command)

        assertTrue(valid.toString(), valid is VoiceCommandInvocation.ConfirmationRequired)
        assertTrue(wrongCreator is VoiceCommandInvocation.Failed)
    }

    @Test
    fun expiredConfirmationNeverReturnsLaunchCapability() {
        val context = RuntimeEnvironment.getApplication()
        val token = PendingIntent.getActivity(
            context, 18, Intent(context, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
        ).apply {
            shadowOf(this).setCreatorPackage(context.packageName)
            shadowOf(this).setCreatorUid(Process.myUid())
        }
        val host = FakeHost(
            catalog = { VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1") },
            invocation = {
                VoiceCommandResultV1(it.requestId, it.commandId, VoiceCommandContractV1.CONFIRMATION_REQUIRED)
            },
        )
        val confirmation = FakeConfirmation(
            risk = VoiceCommandConfirmationContractV1.RISK_DELETION,
            launch = { id ->
                VoiceCommandConfirmationLaunchV1(
                    id, VoiceCommandConfirmationContractV1.OK, "delete", token, SystemClock.elapsedRealtime(),
                )
            },
        )
        val result = VoiceCommandClient(host, confirmation, context.packageName, Process.myUid())
            .invoke(request("req-delete", "delete"), command("delete").copy(confirmationRequired = true))

        assertTrue(result is VoiceCommandInvocation.Failed)
    }

    private fun client(
        host: FakeHost,
        confirmation: FakeConfirmation = FakeConfirmation(),
    ) = VoiceCommandClient(host, confirmation, "com.example.host", 123)

    private class FakeConfirmation(
        private val enableCode: Int = VoiceCommandConfirmationContractV1.OK,
        private val policyCode: Int = VoiceCommandConfirmationContractV1.OK,
        private val risk: Int = VoiceCommandConfirmationContractV1.RISK_ROUTINE,
        private val onEnable: () -> Unit = {},
        private val enableResult: (() -> Int)? = null,
        private val launch: (String) -> VoiceCommandConfirmationLaunchV1 = {
            VoiceCommandConfirmationLaunchV1(it, VoiceCommandConfirmationContractV1.NOT_FOUND)
        },
    ) : IVoiceCommandConfirmationHostV1.Stub() {
        override fun enableInContext(): Int {
            onEnable()
            return enableResult?.invoke() ?: enableCode
        }

        override fun getPolicy(commandId: String, catalogRevision: String) =
            VoiceCommandPolicyV1(commandId, catalogRevision, policyCode, risk)

        override fun getLaunch(requestId: String) = launch(requestId)
    }

    private class FakeHost(
        private val catalog: (String?) -> VoiceCommandCatalogV1,
        private val invocation: (VoiceCommandRequestV1) -> VoiceCommandResultV1 = {
            VoiceCommandResultV1(
                requestId = it.requestId,
                commandId = it.commandId,
                code = VoiceCommandContractV1.FAILED,
            )
        },
    ) : IVoiceCommandHostV1.Stub() {
        override fun getCatalog(cursor: String?): VoiceCommandCatalogV1 = catalog(cursor)

        override fun invoke(request: VoiceCommandRequestV1): VoiceCommandResultV1 = invocation(request)
    }
}
