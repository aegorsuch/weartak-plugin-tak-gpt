package com.weartak.plugin.template.service

import android.os.Bundle
import android.os.Binder
import com.weartak.plugin.sdk.aidl.IWearTakHostCallback
import com.weartak.plugin.sdk.aidl.IWearTakMapLayerControl
import com.weartak.plugin.sdk.aidl.IWearTakPluginControl
import com.weartak.plugin.sdk.MarkerContract
import com.weartak.plugin.sdk.model.AlertRequestParcel
import com.weartak.plugin.sdk.model.CotRequestParcel
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleEvent
import com.weartak.plugin.sdk.lifecycle.PluginLifecycleMachine
import com.weartak.plugin.sdk.model.DeviceStatusParcel
import com.weartak.plugin.sdk.model.HostCapabilitiesParcel
import com.weartak.plugin.sdk.model.HostSettingsParcel
import com.weartak.plugin.sdk.model.CotReadyEventParcel
import com.weartak.plugin.sdk.model.PluginErrorCodes
import com.weartak.plugin.sdk.model.PluginErrorParcel
import com.weartak.plugin.sdk.model.PluginInitParcel
import com.weartak.plugin.sdk.model.MapLayerCommandParcel
import com.weartak.plugin.sdk.model.MarkerParcel
import com.weartak.plugin.sdk.model.PluginLifecycleState
import com.weartak.plugin.sdk.model.PluginStatusParcel
import com.weartak.plugin.sdk.model.SensorEventParcel
import com.weartak.plugin.sdk.model.SharedBufferParcel
import com.weartak.plugin.sdk.model.SettingsApplyMode
import com.weartak.plugin.sdk.model.ToastRequestParcel
import com.weartak.plugin.sdk.commands.confirmation.v1.IVoiceCommandConfirmationHostV1
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandConfirmationContractV1
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandConfirmationLaunchV1
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandPolicyV1
import com.weartak.plugin.sdk.commands.v1.IVoiceCommandHostV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandCatalogV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandContractV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandRequestV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandResultV1
import com.weartak.plugin.takgpt.VoiceCommandCatalogLoad
import com.weartak.plugin.takgpt.BuildConfig
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.Robolectric

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TemplatePluginBinderTest {

    private var lifecycle: PluginLifecycleMachine? = null
    private var binder: TemplatePluginBinder? = null

    private fun newBinderPair(): Pair<PluginLifecycleMachine, TemplatePluginBinder> {
        val lc = PluginLifecycleMachine()
        lc.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val b = TemplatePluginBinder(lc)
        lifecycle = lc
        binder = b
        return lc to b
    }

    @After
    fun tearDown() {
        binder?.shutdownPlugin()
        TemplatePluginRuntime.resetForTests()
        binder = null
        lifecycle = null
    }

    private fun driveToRunning(b: TemplatePluginBinder, cb: RecordingHostCallback) {
        b.registerHostCallback(cb)
        b.initializePluginV2(null, null, null)
        b.startPlugin()
        assertEquals(PluginLifecycleState.RUNNING, b.getStatus().state)
    }

    @Test
    fun initializePlugin_legacyStub_doesNotAdvanceLifecycle() {
        val (_, b) = newBinderPair()
        b.initializePlugin(null, null)
        assertEquals(PluginLifecycleState.BOUND, b.getStatus().state)
    }

    @Test
    fun capabilities_routeLauncherToExternalMainActivity() {
        val (_, b) = newBinderPair()
        val caps = b.getCapabilities()
        assertFalse(caps.hostedMainUi)
        assertTrue(caps.externalMainActivity)
        assertFalse(caps.hostedSettingsUi)
    }

    @Test
    fun pluginInfo_usesConfiguredDisplayName() {
        val lc = PluginLifecycleMachine()
        lc.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
        val b = TemplatePluginBinder(lc, "TAK GPT Dev")
        lifecycle = lc
        binder = b

        assertEquals("TAK GPT Dev", b.getPluginInfo().displayName)
    }

    @Test
    fun pluginService_usesVariantLabelForWearTakMenu() {
        val service = Robolectric.buildService(WearTakPluginTemplateService::class.java).create()
        try {
            val pluginBinder = service.get().onBind(null) as TemplatePluginBinder
            assertEquals(if (BuildConfig.DEBUG) "TAK GPT Dev" else "TAK GPT", pluginBinder.getPluginInfo().displayName)
        } finally {
            service.destroy()
        }
    }

    @Test
    fun startPlugin_doesNotRunTemplateDemo() {
        val (_, b) = newBinderPair()
        driveToRunning(b, RecordingHostCallback())
        assertEquals("idle", b.getMainUiState().getString("last_action"))
    }

    @Test
    fun mainUiState_identifiesTakGptContactAndChatModes() {
        val (_, b) = newBinderPair()
        val state = b.getMainUiState()
        assertEquals("TAK GPT", state.getString("kv_row1_value"))
        assertEquals("Keyboard / hold to talk", state.getString("kv_row2_value"))
        assertEquals("WearTAK chat route unavailable", state.getString("kv_row3_value"))
    }

    @Test
    fun sendChatToTakGpt_doesNotBroadcastEvenWhenChatIsAdvertised() {
        TemplatePluginRuntime.resetForTests()
        val control = RecordingPluginControl()
        TemplatePluginRuntime.attachHost(
            PluginInitParcel(
                hostPackageName = "com.aitech.weartak_civ",
                hostUid = 123,
                pluginIdExpected = "com.weartak.plugin.takgpt",
                hostExtras = Bundle().apply { putBoolean("chatDispatchV1", true) },
            ),
            control,
            null,
            null,
        )

        val outcome = TemplatePluginRuntime.sendChatToTakGpt("  Status report?  ")

        assertFalse(outcome.success)
        assertTrue(outcome.message.contains("Message not sent"))
        assertTrue(control.cotRequests.isEmpty())
        assertFalse(TemplatePluginRuntime.isChatDispatchAvailable())
    }

    @Test
    fun sendChatToTakGpt_doesNotSendWithoutHostCapability() {
        TemplatePluginRuntime.resetForTests()
        val control = RecordingPluginControl()
        TemplatePluginRuntime.attachHost(
            PluginInitParcel(
                hostPackageName = "com.aitech.weartak_civ",
                hostUid = 123,
                pluginIdExpected = "com.weartak.plugin.takgpt",
            ),
            control,
            null,
            null,
        )

        val outcome = TemplatePluginRuntime.sendChatToTakGpt("Hello")

        assertFalse(outcome.success)
        assertTrue(control.cotRequests.isEmpty())
    }

    @Test
    fun contextualCommandsRequireAuthenticatedHostUidAndPackage() {
        var catalogCalls = 0
        val commands = object : IVoiceCommandHostV1.Stub() {
            override fun getCatalog(cursor: String?): VoiceCommandCatalogV1 {
                catalogCalls++
                return VoiceCommandCatalogV1(code = VoiceCommandContractV1.OK, revision = "rev-1")
            }
            override fun invoke(request: VoiceCommandRequestV1) =
                VoiceCommandResultV1(request.requestId, request.commandId, VoiceCommandContractV1.FAILED)
        }
        val confirmation = object : IVoiceCommandConfirmationHostV1.Stub() {
            override fun enableInContext() = VoiceCommandConfirmationContractV1.OK
            override fun getPolicy(commandId: String, catalogRevision: String) =
                VoiceCommandPolicyV1(commandId, catalogRevision, VoiceCommandConfirmationContractV1.NOT_FOUND)
            override fun getLaunch(requestId: String) =
                VoiceCommandConfirmationLaunchV1(requestId, VoiceCommandConfirmationContractV1.NOT_FOUND)
        }
        val extras = Bundle().apply {
            putInt(VoiceCommandContractV1.EXTRA_VERSION, VoiceCommandContractV1.VERSION)
            putBinder(VoiceCommandContractV1.EXTRA_CONTROL, commands)
            putInt(VoiceCommandConfirmationContractV1.EXTRA_VERSION, VoiceCommandConfirmationContractV1.VERSION)
            putBinder(VoiceCommandConfirmationContractV1.EXTRA_CONTROL, confirmation)
        }
        fun attach(hostUid: Int, identityValid: Boolean): VoiceCommandCatalogLoad {
            val lc = PluginLifecycleMachine()
            lc.dispatch(PluginLifecycleEvent.BIND_ATTACHED)
            val plugin = TemplatePluginBinder(lc, "TAK GPT") { _, _ -> identityValid }
            plugin.initializePluginV2(
                PluginInitParcel(
                    hostPackageName = "com.example.host", hostUid = hostUid,
                    pluginIdExpected = "com.weartak.plugin.takgpt.dev", hostExtras = extras,
                ),
                null, null,
            )
            return TemplatePluginRuntime.loadVoiceCommandCatalog()
        }

        assertTrue(attach(Binder.getCallingUid(), false) is VoiceCommandCatalogLoad.Failed)
        assertTrue(attach(Binder.getCallingUid() + 1, true) is VoiceCommandCatalogLoad.Failed)
        assertEquals(0, catalogCalls)
        assertTrue(attach(Binder.getCallingUid(), true) is VoiceCommandCatalogLoad.Ready)
        assertEquals(1, catalogCalls)
    }

    @Test
    fun publishFriendlyMarker_usesValidatedCoordinatesAndFriendlyType() {
        TemplatePluginRuntime.resetForTests()
        val control = RecordingPluginControl()
        TemplatePluginRuntime.attachHost(
            PluginInitParcel(
                hostPackageName = "com.aitech.weartak_civ",
                hostUid = 123,
                pluginIdExpected = "com.weartak.plugin.takgpt",
            ),
            control,
            null,
            null,
        )

        val outcome = TemplatePluginRuntime.publishFriendlyMarker(34.0522, -118.2437)

        assertTrue(outcome.success)
        val marker = control.markerRequests.single()
        assertEquals("Friendly", marker.title)
        assertEquals("a-f-G", marker.attributes.getString(MarkerContract.ATTR_MARKER_TYPE))
        assertEquals(34.0522, marker.attributes.getDouble(MarkerContract.ATTR_LAT), 0.000001)
        assertEquals(-118.2437, marker.attributes.getDouble(MarkerContract.ATTR_LON), 0.000001)
        assertEquals(
            "friendly marker requested; delivery unconfirmed",
            outcome.message,
        )
    }

    @Test
    fun publishFriendlyMarker_rejectsInvalidCoordinates() {
        TemplatePluginRuntime.resetForTests()
        val control = RecordingPluginControl()
        TemplatePluginRuntime.attachHost(
            PluginInitParcel(
                hostPackageName = "com.aitech.weartak_civ",
                hostUid = 123,
                pluginIdExpected = "com.weartak.plugin.takgpt",
            ),
            control,
            null,
            null,
        )

        val outcome = TemplatePluginRuntime.publishFriendlyMarker(91.0, 0.0)

        assertFalse(outcome.success)
        assertTrue(control.markerRequests.isEmpty())
    }

    @Test
    fun invokeMainUiAction_helloWorld_updatesLastAction() {
        val (_, b) = newBinderPair()
        val cb = RecordingHostCallback()
        driveToRunning(b, cb)
        b.invokeMainUiAction(TemplatePluginRuntime.ACTION_HELLO_WORLD, Bundle())
        assertEquals(TemplatePluginRuntime.ACTION_HELLO_WORLD, b.getMainUiState().getString("last_action"))
        assertTrue(b.getMainUiState().getString("last_message")?.contains("hello") == true)
    }

    @Test
    fun mapRun_withoutHost_returnsNotAttached() {
        TemplatePluginRuntime.resetForTests()
        val outcome = TemplatePluginRuntime.runMapDemo()
        assertFalse(outcome.success)
        assertFalse(outcome.attached)
        assertTrue(outcome.message.contains("NOT_ATTACHED"))
    }

    @Test
    fun cepRun_addAndRemove_routesThroughRegistrationApis() {
        TemplatePluginRuntime.resetForTests()
        val service = Robolectric.buildService(WearTakPluginTemplateService::class.java).create().get()
        try {
            val (_, b) = newBinderPair()
            val cb = RecordingHostCallback()
            val control = RecordingPluginControl(
                hostCapabilities = HostCapabilitiesParcel(cepRules = true),
            )
            b.registerHostCallback(cb)
            b.initializePluginV2(null, control, null)
            b.startPlugin()

            val addOutcome = TemplatePluginRuntime.runCepDemo()
            assertTrue(addOutcome.success)
            assertTrue(addOutcome.message.contains("registered"))
            assertEquals(1, control.registerCalls.size)

            val addCall = control.registerCalls.single()
            assertTrue(addCall.rulesJson.contains(addCall.pluginId))
            assertTrue(addCall.rulesJson.contains(addCall.sensorKey))
            assertFalse(addCall.rulesJson.contains("com.weartak.plugin.example.cep"))

            val removeOutcome = TemplatePluginRuntime.runCepDemo(Bundle().apply { putString("operation", "remove") })
            assertTrue(removeOutcome.success)
            assertTrue(removeOutcome.message.contains("removed"))
            assertEquals(1, control.unregisterCalls.size)
        } finally {
            service.onDestroy()
            TemplatePluginRuntime.resetForTests()
        }
    }

    @Test
    fun cepRun_usesLoadedAssetTemplate_andClearsOnServiceDestroy() {
        TemplatePluginRuntime.resetForTests()
        val service = Robolectric.buildService(WearTakPluginTemplateService::class.java).create().get()
        try {
            val (_, b) = newBinderPair()
            val cb = RecordingHostCallback()
            val control = RecordingPluginControl(
                hostCapabilities = HostCapabilitiesParcel(cepRules = true),
            )
            b.registerHostCallback(cb)
            b.initializePluginV2(null, control, null)
            b.startPlugin()

            val outcome = TemplatePluginRuntime.runCepDemo()
            assertTrue(outcome.success)
            assertEquals(1, control.registerCalls.size)

            val call = control.registerCalls.single()
            assertTrue(call.rulesJson.contains(call.pluginId))
            assertTrue(call.rulesJson.contains(call.sensorKey))
            assertFalse(call.rulesJson.contains("com.weartak.plugin.example.cep"))

            service.onDestroy()
            val afterDestroy = TemplatePluginRuntime.runCepDemo()
            assertFalse(afterDestroy.success)
            assertTrue(afterDestroy.message.contains("asset missing"))
            assertEquals(1, control.registerCalls.size)
        } finally {
            TemplatePluginRuntime.resetForTests()
        }
    }

    @Test
    fun cepRun_removeDoesNotNeedAssetWhenCleared() {
        val service = Robolectric.buildService(WearTakPluginTemplateService::class.java).create().get()
        try {
            TemplatePluginRuntime.resetForTests()
            val (_, b) = newBinderPair()
            val cb = RecordingHostCallback()
            val control = RecordingPluginControl(
                hostCapabilities = HostCapabilitiesParcel(cepRules = true),
            )
            b.registerHostCallback(cb)
            b.initializePluginV2(null, control, null)
            b.startPlugin()

            val removeOutcome = TemplatePluginRuntime.runCepDemo(Bundle().apply { putString("operation", "remove") })
            assertTrue(removeOutcome.success)
            assertTrue(removeOutcome.message.contains("removed"))
            assertEquals(1, control.unregisterCalls.size)
            assertTrue(control.registerCalls.isEmpty())
        } finally {
            service.onDestroy()
            TemplatePluginRuntime.resetForTests()
        }
    }

    @Test
    fun mapRun_addAndRemove_routesThroughLayerCommands() {
        val (_, b) = newBinderPair()
        val cb = RecordingHostCallback()
        val control = RecordingPluginControl(
            hostCapabilities = HostCapabilitiesParcel(mapLayers = true),
        )
        b.registerHostCallback(cb)
        b.initializePluginV2(null, control, null)
        b.startPlugin()

        val addOutcome = TemplatePluginRuntime.runMapDemo()
        assertTrue(addOutcome.success)
        assertTrue(addOutcome.message.contains("published"))
        assertEquals(1, control.mapLayerControl.commands.size)
        assertEquals(1, control.mapLayerControl.commands.single().commandCode)

        val removeOutcome = TemplatePluginRuntime.runMapDemo(Bundle().apply { putString("operation", "remove") })
        assertTrue(removeOutcome.success)
        assertTrue(removeOutcome.message.contains("removed"))
        assertEquals(2, control.mapLayerControl.commands.size)
        assertEquals(2, control.mapLayerControl.commands.last().commandCode)
    }

    @Test
    fun restartRequiredWhileRunning_transitionsToReadyAndUpdatesDerivedState() {
        val (_, b) = newBinderPair()
        val cb = RecordingHostCallback()
        driveToRunning(b, cb)
        cb.clearNotifications()
        b.applySettings(Bundle().apply { putBoolean("enable_stream", false) })
        assertEquals(PluginLifecycleState.READY, b.getStatus().state)
        assertTrue(b.getStatus().message.contains("stream=off"))
        assertEquals(0, b.getStatus().detailCode)
        assertEquals(listOf("settings", "main", "status"), cb.notificationOrder)
        assertFalse(b.getSettingsValues().getBoolean("enable_stream"))
        assertEquals("TAK GPT", b.getMainUiState().getString("kv_row1_value"))
    }

    @Test
    fun invalidSettings_reportsValidationError_andDoesNotMutateToggles() {
        val (_, b) = newBinderPair()
        val cb = RecordingHostCallback()
        driveToRunning(b, cb)
        b.applySettings(Bundle().apply { putBoolean("bad", true) })
        assertEquals(1, cb.errors.size)
        assertEquals(PluginErrorCodes.VALIDATION_FAILED, cb.errors.single().code)
        assertTrue(b.getSettingsValues().getBoolean("enable_stream"))
    }

    @Test
    fun afterShutdown_applySettingsDoesNotMutateToggles() {
        val (_, b) = newBinderPair()
        val cb = RecordingHostCallback()
        driveToRunning(b, cb)
        b.applySettings(Bundle().apply { putBoolean("enable_stream", true) })
        b.shutdownPlugin()
        cb.clearAll()
        b.applySettings(Bundle().apply { putBoolean("enable_stream", false) })
        assertTrue(b.getSettingsValues().getBoolean("enable_stream"))
        assertTrue(cb.notificationOrder.isEmpty())
        assertTrue(cb.errors.isEmpty())
    }

    @Test
    fun schema_exposes_all_settings_configurables_and_host_snapshot_is_reflected() {
        val (_, b) = newBinderPair()
        b.onHostSettingsChanged(
            HostSettingsParcel(
                revision = 7,
                hostApiVersion = 1,
                hostPackageName = "com.host.example",
                snapshotTimeUtcMillis = 123456789L,
                callsign = "TEST-01",
                team = "Cyan",
                role = "Leader",
                reportingIntervalSecs = 30,
                desiredReportingIntervalSecs = 15,
                takConnected = true,
                sitxConnected = false,
                cotConnected = true,
            ),
        )

        val schema = b.getSettingsSchema()
        val fieldIds = schema.fields.map { it.fieldId }
        assertTrue(fieldIds.containsAll(
            listOf(
                "enable_stream",
                "report_mode",
                "operator_label",
                "stream_interval_ms",
                "burst_window_secs",
                "fallback_mode",
                "offline_note",
                "host_callsign",
                "host_team",
                "host_role",
                "tak_connected",
                "sitx_connected",
                "cot_connected",
            ),
        ))

        val status = b.getStatus()
        assertTrue(status.message.contains("TEST-01"))
        assertTrue(status.message.contains("host="))

        val mainUi = b.getMainUiState()
        assertEquals("TEST-01", mainUi.getString("kv_row4_value"))
        assertEquals("CoT up", mainUi.getString("kv_row5_value"))

        val applyResult = b.applySettingsWithResult(
            Bundle().apply {
                putBoolean("enable_stream", false)
                putString("report_mode", "summary")
                putString("operator_label", "Alpha")
                putDouble("stream_interval_ms", 2500.0)
                putDouble("burst_window_secs", 10.0)
            },
            SettingsApplyMode.PARTIAL_PATCH,
        )
        assertTrue(applyResult.success)
        assertNotNull(applyResult.values)
    }

    @Test
    fun afterShutdown_startPlugin_lifecycleRemainsShutdown() {
        val (_, b) = newBinderPair()
        val cb = RecordingHostCallback()
        driveToRunning(b, cb)
        b.shutdownPlugin()
        b.startPlugin()
        assertEquals(PluginLifecycleState.SHUTDOWN, b.getStatus().state)
    }

    private class RecordingHostCallback : IWearTakHostCallback.Stub() {
        val notificationOrder = mutableListOf<String>()
        val errors = mutableListOf<PluginErrorParcel>()

        fun clearNotifications() {
            notificationOrder.clear()
        }

        fun clearAll() {
            notificationOrder.clear()
            errors.clear()
        }

        override fun onPluginSettingsValuesChanged() {
            notificationOrder += "settings"
        }

        override fun onPluginMainUiStateChanged() {
            notificationOrder += "main"
        }

        override fun onPluginStatusChanged(status: PluginStatusParcel?) {
            notificationOrder += "status"
        }

        override fun onPluginError(error: PluginErrorParcel) {
            errors += error
        }

        override fun onSensorEvent(event: SensorEventParcel?) = Unit
        override fun onSensorBatchEvent(events: MutableList<SensorEventParcel>?) = Unit
        override fun onCotReadyEvent(event: CotReadyEventParcel?) = Unit
        override fun onPluginSettingsSchemaChanged() = Unit
        override fun onPluginMainUiSchemaChanged() = Unit
        override fun onSharedBufferAvailable(buffer: SharedBufferParcel?) = Unit
    }

    private class RecordingPluginControl(
        private val hostCapabilities: HostCapabilitiesParcel = HostCapabilitiesParcel(),
    ) : IWearTakPluginControl.Stub() {

        data class RegisterCall(val pluginId: String, val sensorKey: String, val rulesJson: String)

        val registerCalls = mutableListOf<RegisterCall>()
        val unregisterCalls = mutableListOf<Pair<String, String>>()
        val cotRequests = mutableListOf<CotRequestParcel>()
        val markerRequests = mutableListOf<MarkerParcel>()
        val mapLayerControl = RecordingMapLayerControl()

        override fun requestCotDispatch(request: CotRequestParcel?) {
            if (request != null) cotRequests += request
        }

        override fun requestAlert(request: AlertRequestParcel?) = Unit

        override fun requestToast(request: ToastRequestParcel?) = Unit

        override fun requestMarkerPublish(marker: MarkerParcel?) {
            if (marker != null) markerRequests += marker
        }

        override fun requestMarkerUpdate(marker: MarkerParcel?) = Unit

        override fun requestMarkerClear(marker: MarkerParcel?) = Unit

        override fun getDeviceStatus(): DeviceStatusParcel = DeviceStatusParcel(online = false)

        override fun registerCepRules(pluginId: String?, sensorKey: String?, rulesJson: String?) {
            if (pluginId != null && sensorKey != null && rulesJson != null) {
                registerCalls += RegisterCall(pluginId, sensorKey, rulesJson)
            }
        }

        override fun unregisterCepRules(pluginId: String?, sensorKey: String?) {
            if (pluginId != null && sensorKey != null) {
                unregisterCalls += pluginId to sensorKey
            }
        }

        override fun applyCepRuleEvent(event: com.weartak.plugin.sdk.model.CepRuleEventParcel?) = Unit

        override fun isCotConnected(): Boolean = false

        override fun getHostCapabilities(): HostCapabilitiesParcel = hostCapabilities

        override fun getMapLayerControl(): IWearTakMapLayerControl? = mapLayerControl
    }

    private class RecordingMapLayerControl : IWearTakMapLayerControl.Stub() {
        val commands = mutableListOf<MapLayerCommandParcel>()

        override fun isMapLayerSupported(): Boolean = true

        override fun applyLayerCommand(command: MapLayerCommandParcel?): Int {
            if (command != null) {
                commands += command
            }
            return 0
        }
    }
}
