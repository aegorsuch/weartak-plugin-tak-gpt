package com.weartak.plugin.takgpt

import android.app.PendingIntent
import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import com.weartak.plugin.template.service.TemplatePluginRuntime
import com.weartak.plugin.sdk.commands.v1.VoiceCommandContractV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandArgumentV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandArgumentSpecV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandProvenanceV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandResultV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandV1
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.vosk.android.RecognitionListener

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MainActivityCleanupTest {
    @After
    fun tearDown() {
        TemplatePluginRuntime.resetForTests()
    }

    @Test
    fun launch_showsMicrophoneAndLogsWithoutModeButtons() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val views = descendants(controller.get().window.decorView)
            val mic = MainActivity::class.java.getDeclaredField("micButton")
                .apply { isAccessible = true }.get(controller.get()) as Button
            assertEquals(View.VISIBLE, (mic.parent as View).visibility)
            assertEquals(View.GONE, (views.filterIsInstance<EditText>().single().parent.parent as View).visibility)
            assertFalse(views.filterIsInstance<Button>().any { it.text.toString() in listOf("Keyboard", "Voice", "Hold") })
            assertNotNull(mic.compoundDrawables[1])
            assertEquals(1, views.filterIsInstance<Switch>().size)
        } finally {
            controller.destroy()
        }
    }

    @Test
    @Config(sdk = [34], shadows = [VoiceDiagnosticLogTest.AtomicFileRenameShadow::class])
    fun voiceLogRequiresOptInAndConfirmsDeletion() {
        val controller = startedWithoutSpeechModel()
        val activity = controller.get()
        val log = VoiceDiagnosticLog(activity)
        try {
            log.clear()
            log.setEnabled(false)
            MainActivity::class.java.getDeclaredMethod("refreshVoiceLogButton")
                .apply { isAccessible = true }.invoke(activity)
            val button = descendants(activity.window.decorView).filterIsInstance<Switch>().single()
            button.performClick()
            assertTrue(log.isEnabled())
            assertTrue(button.isChecked)
            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertEquals(View.GONE, status.visibility)
            log.record("drop friendly labeled pizza")

            button.performClick()
            assertFalse(log.isEnabled())
            assertFalse(button.isChecked)
            button.performLongClick()
            val clearMenu = ShadowDialog.getLatestDialog() as AlertDialog
            clearMenu.listView.performItemClick(null, 2, 2)
            assertEquals(1, log.readEntries().size)
            val confirmation = ShadowDialog.getLatestDialog() as AlertDialog
            confirmation.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(log.readEntries().isEmpty())
        } finally {
            log.clear()
            log.setEnabled(false)
            controller.pause().stop().destroy()
        }
    }

    @Test
    @Config(sdk = [34], shadows = [VoiceDiagnosticLogTest.AtomicFileRenameShadow::class])
    fun optedInVoiceLogKeepsRecognizedText() {
        val controller = startedWithoutSpeechModel()
        val activity = controller.get()
        val log = VoiceDiagnosticLog(activity)
        try {
            log.clear()
            log.setEnabled(true)
            MainActivity::class.java.getDeclaredField("awaitingFinalResult")
                .apply { isAccessible = true }.setBoolean(activity, true)
            val listener = MainActivity::class.java.getDeclaredMethod(
                "recognitionListener", Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }.invoke(activity, 0) as RecognitionListener
            listener.onFinalResult("""{"text":"drop friendly labeled pizza"}""")
            assertEquals("drop friendly labeled pizza", log.readEntries().single().text)
        } finally {
            controller.pause().stop().destroy()
            log.clear()
            log.setEnabled(false)
        }
    }

    @Test
    @Config(sdk = [34], shadows = [VoiceDiagnosticLogTest.AtomicFileRenameShadow::class])
    fun contactSharingDoesNotFallbackWhenHostCapabilityIsUnavailable() {
        val controller = startedWithoutSpeechModel()
        val activity = controller.get()
        try {
            val button = descendants(activity.window.decorView).filterIsInstance<Switch>().single()
            button.performLongClick()
            val menu = ShadowDialog.getLatestDialog() as AlertDialog
            menu.listView.performItemClick(null, 3, 3)
            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertEquals(activity.getString(R.string.voice_log_contact_unavailable), status.text.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun backgroundingWhileLogStagesDoesNotLeavePreparingStatus() {
        val controller = startedWithoutSpeechModel()
        val activity = controller.get()
        try {
            MainActivity::class.java.getDeclaredField("logShareStaging")
                .apply { isAccessible = true }.setBoolean(activity, true)
            controller.pause()
            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertEquals(activity.getString(R.string.voice_log_contact_interrupted), status.text.toString())
        } finally {
            controller.stop().destroy()
        }
    }

    @Test
    fun listeningButton_usesIconAndAccessibleReleaseHint() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val mic = MainActivity::class.java.getDeclaredField("micButton")
                .apply { isAccessible = true }.get(activity) as Button
            MainActivity::class.java.getDeclaredField("isListening")
                .apply { isAccessible = true }.setBoolean(activity, true)
            MainActivity::class.java.getDeclaredMethod("updateMicButton")
                .apply { isAccessible = true }.invoke(activity)

            assertEquals("", mic.text.toString())
            assertNotNull(mic.compoundDrawables[1])
            assertEquals(activity.getString(R.string.chat_release_to_finish), mic.contentDescription.toString())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun modelLoadFailure_leavesMicAvailableToRetry() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            MainActivity::class.java.getDeclaredField("activityStarted")
                .apply { isAccessible = true }.setBoolean(activity, true)
            MainActivity::class.java.getDeclaredMethod("failOfflineModelLoad", Throwable::class.java)
                .apply { isAccessible = true }.invoke(activity, IllegalStateException("test"))
            val mic = MainActivity::class.java.getDeclaredField("micButton")
                .apply { isAccessible = true }.get(activity) as Button
            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertTrue(mic.isEnabled)
            assertEquals(activity.getString(R.string.chat_model_load_failed), status.text.toString())
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun notFoundResult_explainsUnavailablePoint() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val command = VoiceCommandV1(
                commandId = "builtin.marker.clear_by_title",
                source = VoiceCommandContractV1.SOURCE_BUILT_IN,
                sourcePluginId = null,
                sourceLabel = "WearTAK",
                label = "Clear point",
            )
            val result = VoiceCommandResultV1("request", command.commandId, VoiceCommandContractV1.NOT_FOUND)
            val message = MainActivity::class.java.getDeclaredMethod(
                "voiceCommandResultMessage", VoiceCommandV1::class.java, VoiceCommandResultV1::class.java, List::class.java,
            ).apply { isAccessible = true }.invoke(activity, command, result, emptyList<VoiceCommandArgumentV1>())
            assertEquals(activity.getString(R.string.chat_point_not_found), message)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun acceptedPoint_reportsRequestedTypeAndTitleWithoutClaimingPlacement() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val command = VoiceCommandV1(
                commandId = "builtin.marker.drop_at_location",
                source = VoiceCommandContractV1.SOURCE_BUILT_IN,
                sourcePluginId = null,
                sourceLabel = "WearTAK",
                label = "Drop point",
            )
            val arguments = listOf(
                VoiceCommandArgumentV1("type", VoiceCommandContractV1.TYPE_STRING, stringValue = "Friendly"),
                VoiceCommandArgumentV1("title", VoiceCommandContractV1.TYPE_STRING, stringValue = "Home"),
            )
            val result = VoiceCommandResultV1("request", command.commandId, VoiceCommandContractV1.ACCEPTED)
            val render = MainActivity::class.java.getDeclaredMethod(
                "voiceCommandResultMessage", VoiceCommandV1::class.java, VoiceCommandResultV1::class.java, List::class.java,
            ).apply { isAccessible = true }
            assertEquals("Friendly point requested.\nTitle: Home", render.invoke(activity, command, result, arguments))
            assertEquals(
                activity.getString(R.string.chat_local_command_accepted),
                render.invoke(activity, command, result, arguments.dropLast(1)),
            )
            assertEquals(
                activity.getString(R.string.chat_local_command_accepted),
                render.invoke(activity, command.copy(commandId = "builtin.open.chat"), result, arguments),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun timeQueryResult_displaysHostTimeAndProvenance() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val command = VoiceCommandV1(
                commandId = "builtin.query.time_utc",
                source = VoiceCommandContractV1.SOURCE_BUILT_IN,
                sourcePluginId = null,
                sourceLabel = "WearTAK",
                label = "Time (UTC)",
                readOnly = true,
                outputs = listOf(VoiceCommandArgumentSpecV1("value", "Time", VoiceCommandContractV1.TYPE_STRING, true)),
            )
            val result = VoiceCommandResultV1(
                "request",
                command.commandId,
                VoiceCommandContractV1.OK,
                values = listOf(VoiceCommandArgumentV1("value", VoiceCommandContractV1.TYPE_STRING, stringValue = "1520Z")),
                provenance = listOf(VoiceCommandProvenanceV1("host", "WearTAK", "device clock")),
            )
            val render = MainActivity::class.java.getDeclaredMethod(
                "voiceCommandResultMessage", VoiceCommandV1::class.java, VoiceCommandResultV1::class.java, List::class.java,
            ).apply { isAccessible = true }
            assertEquals(
                "Time: 1520Z\nWearTAK (device clock)",
                render.invoke(controller.get(), command, result, emptyList<VoiceCommandArgumentV1>()),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun routePointCount_displaysHostValueOrUnavailableMessage() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val command = VoiceCommandV1(
                commandId = "builtin.query.route_point_count",
                source = VoiceCommandContractV1.SOURCE_BUILT_IN,
                sourcePluginId = null,
                sourceLabel = "WearTAK",
                label = "Total route points",
                readOnly = true,
                outputs = listOf(VoiceCommandArgumentSpecV1("value", "Route points", VoiceCommandContractV1.TYPE_LONG, true)),
            )
            val success = VoiceCommandResultV1(
                "request",
                command.commandId,
                VoiceCommandContractV1.OK,
                values = listOf(VoiceCommandArgumentV1("value", VoiceCommandContractV1.TYPE_LONG, longValue = 15)),
                provenance = listOf(VoiceCommandProvenanceV1("host", "WearTAK", "route snapshot")),
            )
            val unavailable = VoiceCommandResultV1(
                "request",
                command.commandId,
                VoiceCommandContractV1.FAILED,
                message = "No active route",
            )
            val render = MainActivity::class.java.getDeclaredMethod(
                "voiceCommandResultMessage", VoiceCommandV1::class.java, VoiceCommandResultV1::class.java, List::class.java,
            ).apply { isAccessible = true }
            assertEquals(
                "Route points: 15\nWearTAK (route snapshot)",
                render.invoke(controller.get(), command, success, emptyList<VoiceCommandArgumentV1>()),
            )
            assertEquals(
                "No active route",
                render.invoke(controller.get(), command, unavailable, emptyList<VoiceCommandArgumentV1>()),
            )
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun status_appearsBelowMic() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val mic = MainActivity::class.java.getDeclaredField("micButton")
                .apply { isAccessible = true }.get(activity) as Button
            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            MainActivity::class.java.getDeclaredMethod("setStatus", CharSequence::class.java)
                .apply { isAccessible = true }.invoke(activity, activity.getString(R.string.chat_no_speech))

            val voicePanel = mic.parent as LinearLayout
            assertEquals(voicePanel, status.parent)
            assertTrue(voicePanel.indexOfChild(status) > voicePanel.indexOfChild(mic))
            assertEquals(View.VISIBLE, status.visibility)
        } finally {
            controller.destroy()
        }
    }

    private fun startedWithoutSpeechModel() =
        Robolectric.buildActivity(MainActivity::class.java).create().also { controller ->
            val panel = MainActivity::class.java.getDeclaredField("voicePanel")
                .apply { isAccessible = true }.get(controller.get()) as View
            panel.visibility = View.GONE
            controller.start().resume().visible()
        }

    @Test
    fun finalSpeechResult_submitsOnlyAfterReleaseAndIgnoresDuplicateCallbacks() {
        val controller = startedWithoutSpeechModel()
        try {
            val activity = controller.get()
            val views = descendants(activity.window.decorView)
            val composer = views.filterIsInstance<EditText>().single()
            val listenerMethod = MainActivity::class.java.getDeclaredMethod(
                "recognitionListener",
                Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }
            val listener = listenerMethod.invoke(activity, 0) as RecognitionListener
            listener.onFinalResult("""{"text":"drop point"}""")
            assertEquals("", composer.text.toString())

            val awaiting = MainActivity::class.java.getDeclaredField("awaitingFinalResult")
                .apply { isAccessible = true }
            awaiting.setBoolean(activity, true)
            listener.onFinalResult("""{"text":"drop point"}""")
            assertEquals("drop point", composer.text.toString())
            assertFalse(views.filterIsInstance<Button>().single { it.text.toString() == "Send" }.isEnabled)

            listener.onFinalResult("""{"text":"duplicate"}""")
            assertEquals("drop point", composer.text.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun confirmationDoesNotLaunchWhileActivityIsNotResumed() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).create()
        try {
            val activity = controller.get()
            val token = PendingIntent.getActivity(
                activity, 29, Intent(activity, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
            MainActivity::class.java.getDeclaredMethod(
                "launchHostConfirmation", PendingIntent::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }.invoke(activity, token, SystemClock.elapsedRealtime() + 30_000, 0)

            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertEquals(activity.getString(R.string.chat_local_confirmation_unavailable), status.text.toString())
            assertEquals(null, shadowOf(activity).nextStartedActivity)
        } finally {
            controller.destroy()
        }
    }

    @Test
    fun pointCommandDoesNotFallBackToLegacyMarkerDispatch() {
        val controller = startedWithoutSpeechModel()
        try {
            val activity = controller.get()
            MainActivity::class.java.getDeclaredMethod(
                "runLocalFallback", LocalVoiceCommand::class.java,
            ).apply { isAccessible = true }.invoke(activity, LocalVoiceCommand.DROP_FRIENDLY_AT_LOCATION)

            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertEquals(activity.getString(R.string.chat_marker_command_unavailable), status.text.toString())
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun confirmationLaunchesFromResumedActivityWithoutClaimingCompletion() {
        val controller = startedWithoutSpeechModel()
        try {
            val activity = controller.get()
            val token = PendingIntent.getActivity(
                activity, 30, Intent(activity, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
            MainActivity::class.java.getDeclaredMethod(
                "launchHostConfirmation", PendingIntent::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }.invoke(activity, token, SystemClock.elapsedRealtime() + 30_000, 0)

            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertEquals(activity.getString(R.string.chat_local_confirmation_pending), status.text.toString())
            assertNotNull(shadowOf(activity).nextStartedActivity)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun confirmationDoesNotLaunchAfterActivityWasPausedAndResumed() {
        val controller = startedWithoutSpeechModel()
        try {
            val activity = controller.get()
            val token = PendingIntent.getActivity(
                activity, 31, Intent(activity, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT,
            )
            controller.pause().resume()
            MainActivity::class.java.getDeclaredMethod(
                "launchHostConfirmation", PendingIntent::class.java, Long::class.javaPrimitiveType, Int::class.javaPrimitiveType,
            ).apply { isAccessible = true }.invoke(activity, token, SystemClock.elapsedRealtime() + 30_000, 0)

            val status = MainActivity::class.java.getDeclaredField("statusView")
                .apply { isAccessible = true }.get(activity) as TextView
            assertEquals(activity.getString(R.string.chat_local_confirmation_unavailable), status.text.toString())
            assertEquals(null, shadowOf(activity).nextStartedActivity)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    private fun descendants(view: View): List<View> =
        listOf(view) + if (view is ViewGroup) {
            (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        } else {
            emptyList()
        }
}
