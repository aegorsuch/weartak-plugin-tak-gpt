package com.weartak.plugin.takgpt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCommandInputParserTest {
    @Test
    fun selectRequiresExactCommandLabelOrSourceAndLabel() {
        val command = command("open-map", "WearTAK", "Open Map")

        assertEquals(
            VoiceCommandSelection.Selected(command),
            VoiceCommandInputParser.select("Open Map!", listOf(command)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(command),
            VoiceCommandInputParser.select("WearTAK Open Map", listOf(command)),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("please open map", listOf(command)),
        )
    }

    @Test
    fun selectReportsDuplicateLabelsAsAmbiguous() {
        val commands = listOf(
            command("plugin-a-action", "Plugin A", "Start"),
            command("plugin-b-action", "Plugin B", "Start"),
        )

        val selection = VoiceCommandInputParser.select("Start", commands)

        assertTrue(selection is VoiceCommandSelection.Ambiguous)
        assertEquals(
            VoiceCommandSelection.Selected(commands[0]),
            VoiceCommandInputParser.select("Plugin A Start", commands),
        )
    }

    @Test
    fun selectDoesNotDispatchDisabledCommands() {
        val command = command("open-map", "WearTAK", "Open Map").copy(enabled = false)

        assertEquals(
            VoiceCommandSelection.Disabled(command),
            VoiceCommandInputParser.select("Open Map", listOf(command)),
        )
    }

    @Test
    fun timeQueriesRequireExpectedReadOnlyHostSchema() {
        val value = input("value", VoiceCommandValueType.STRING)
        val local = command("builtin.query.time_local", "WearTAK", "Time (Local)")
            .copy(readOnly = true, outputs = listOf(value))
        val utc = command("builtin.query.time_utc", "WearTAK", "Time (UTC)")
            .copy(readOnly = true, outputs = listOf(value))
        for (phrase in listOf("What time is it?", "What's the time?", "whats the time", "What is the local time?", "Local time")) {
            assertEquals(VoiceCommandSelection.Selected(local), VoiceCommandInputParser.select(phrase, listOf(local, utc)))
            assertTrue(VoiceCommandInputParser.looksLikeReadOnlyQuery(phrase))
        }
        for (phrase in listOf("What time is it in UTC?", "What is Zulu time?", "What is the time in Zulu?", "Zulu time")) {
            assertEquals(VoiceCommandSelection.Selected(utc), VoiceCommandInputParser.select(phrase, listOf(local, utc)))
            assertTrue(VoiceCommandInputParser.looksLikeReadOnlyQuery(phrase))
        }
        assertEquals(
            VoiceCommandSelection.Disabled(local.copy(enabled = false)),
            VoiceCommandInputParser.select("What time is it?", listOf(local.copy(enabled = false))),
        )
        for (invalid in listOf(
            local.copy(readOnly = false),
            local.copy(confirmationRequired = true),
            local.copy(inputs = listOf(input("value", VoiceCommandValueType.STRING))),
            local.copy(outputs = emptyList()),
            local.copy(outputs = listOf(input("value", VoiceCommandValueType.LONG))),
            local.copy(sourcePluginId = "other.plugin"),
        )) {
            assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("What time is it?", listOf(invalid)))
            assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("Time (Local)", listOf(invalid)))
        }
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("What time is it in Tokyo?", listOf(local, utc)),
        )
        assertFalse(VoiceCommandInputParser.looksLikeReadOnlyQuery("What time is it in Tokyo?"))
    }

    @Test
    fun routeQueriesRequireExpectedReadOnlyNumericSchema() {
        val value = input("value", VoiceCommandValueType.LONG)
        val point = command("builtin.query.route_point", "WearTAK", "Current route target point")
            .copy(readOnly = true, outputs = listOf(value))
        val count = command("builtin.query.route_point_count", "WearTAK", "Total route points")
            .copy(readOnly = true, outputs = listOf(value))
        for (phrase in listOf("Current route target point", "What is my current route target point?")) {
            assertEquals(VoiceCommandSelection.Selected(point), VoiceCommandInputParser.select(phrase, listOf(point, count)))
            assertTrue(VoiceCommandInputParser.looksLikeReadOnlyQuery(phrase))
        }
        for (phrase in listOf("How many points are in the route?", "Route point count")) {
            assertEquals(VoiceCommandSelection.Selected(count), VoiceCommandInputParser.select(phrase, listOf(point, count)))
            assertTrue(VoiceCommandInputParser.looksLikeReadOnlyQuery(phrase))
        }
        for (invalid in listOf(
            point.copy(readOnly = false),
            point.copy(confirmationRequired = true),
            point.copy(inputs = listOf(input("value", VoiceCommandValueType.LONG))),
            point.copy(outputs = emptyList()),
            point.copy(outputs = listOf(input("value", VoiceCommandValueType.STRING))),
            point.copy(sourcePluginId = "other.plugin"),
        )) {
            assertEquals(
                VoiceCommandSelection.NotFound,
                VoiceCommandInputParser.select("What is my current route target point?", listOf(invalid)),
            )
            assertEquals(
                VoiceCommandSelection.NotFound,
                VoiceCommandInputParser.select("Current route target point", listOf(invalid)),
            )
        }
        assertFalse(VoiceCommandInputParser.looksLikeReadOnlyQuery("How many checkpoints are left?"))
    }

    @Test
    fun naturalReadOnlyQueryAliasesUseOnlyMatchingHostCommands() {
        val commands = listOf(
            command("builtin.query.time_local", "WearTAK", "Time (Local)")
                .copy(readOnly = true, outputs = listOf(input("value", VoiceCommandValueType.STRING))),
            command("builtin.query.time_utc", "WearTAK", "Time (UTC)")
                .copy(readOnly = true, outputs = listOf(input("value", VoiceCommandValueType.STRING))),
            command("builtin.query.route_point", "WearTAK", "Current route target point")
                .copy(readOnly = true, outputs = listOf(input("value", VoiceCommandValueType.LONG))),
            command("builtin.query.route_point_count", "WearTAK", "Total route points")
                .copy(readOnly = true, outputs = listOf(input("value", VoiceCommandValueType.LONG))),
        )
        val phrases = mapOf(
            "What's the local time?" to 0,
            "Whats the local time" to 0,
            "What is the time in UTC?" to 1,
            "What's the time in UTC?" to 1,
            "Whats the time in UTC" to 1,
            "What's the time in Zulu?" to 1,
            "Whats the time in Zulu" to 1,
            "What is my route target point?" to 2,
            "What's my route target point?" to 2,
            "Whats my route target point" to 2,
            "How many points are in my route?" to 3,
        )
        for ((phrase, index) in phrases) {
            assertTrue(VoiceCommandInputParser.looksLikeReadOnlyQuery(phrase))
            assertEquals(VoiceCommandSelection.Selected(commands[index]), VoiceCommandInputParser.select(phrase, commands))
            assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select(phrase, emptyList()))
            assertEquals(
                VoiceCommandSelection.NotFound,
                VoiceCommandInputParser.select(phrase, listOf(commands[index].copy(readOnly = false))),
            )
        }
        assertFalse(VoiceCommandInputParser.looksLikeReadOnlyQuery("How many points are left on my route?"))
    }

    @Test
    fun selectParsesMarkerTypeAndFreeFormTitleFromSingleUtterance() {
        val command = command("builtin.marker.drop_at_location", "WearTAK", "Drop marker at my location")
            .copy(inputs = listOf(
                input("type", VoiceCommandValueType.STRING),
                input("title", VoiceCommandValueType.STRING),
            ))

        assertEquals(
            VoiceCommandSelection.Selected(
                command,
                mapOf("type" to "Friendly", "title" to "Pizza"),
            ),
            VoiceCommandInputParser.select(
                "Drop Friendly 2525D at my location with title Pizza",
                listOf(command),
            ),
        )
    }

    @Test
    fun selectParses2525DPointDropAsFriendlyWithFreeFormTitle() {
        val command = command("builtin.marker.drop_at_location", "WearTAK", "Drop marker at my location")
            .copy(inputs = listOf(
                input("type", VoiceCommandValueType.STRING),
                input("title", VoiceCommandValueType.STRING),
            ))

        assertEquals(
            VoiceCommandSelection.Selected(command, mapOf("type" to "Friendly", "title" to "Pizza")),
            VoiceCommandInputParser.select(
                "Drop 2525D point at my location with title Pizza",
                listOf(command),
            ),
        )
    }

    @Test
    fun selectParsesShortPointAndFriendlyAtMeCommands() {
        val command = command("builtin.marker.drop_at_location", "WearTAK", "Drop marker at my location")
            .copy(inputs = listOf(
                input("type", VoiceCommandValueType.STRING),
                input("title", VoiceCommandValueType.STRING),
            ))
        for (utterance in listOf(
            "drop point",
            "drop a point",
            "drop friendly at me",
            "drop a friendly point at me",
            "place a marker at me",
        )) {
            assertEquals(
                VoiceCommandSelection.Selected(command, mapOf("type" to "Friendly", "title" to "Point")),
                VoiceCommandInputParser.select(utterance, listOf(command)),
            )
            assertTrue(VoiceCommandInputParser.looksLikeMarkerCommand(utterance))
        }
        assertFalse(VoiceCommandInputParser.looksLikeMarkerCommand("tell me about markers"))
    }

    @Test
    fun pointAlternatesResolveOnlyToHostMarkerCommand() {
        val marker = command("builtin.marker.drop_at_location", "WearTAK", "Drop marker at my location")
            .copy(inputs = listOf(input("type", VoiceCommandValueType.STRING), input("title", VoiceCommandValueType.STRING)))
        for (phrase in listOf("call a point", "please place a point", "could you drop a marker at me")) {
            assertEquals(
                VoiceCommandSelection.Selected(marker, mapOf("type" to "Friendly", "title" to "Point")),
                VoiceCommandInputParser.select(phrase, listOf(marker)),
            )
            assertTrue(VoiceCommandInputParser.looksLikeMarkerCommand(phrase))
            assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select(phrase, emptyList()))
        }
        assertEquals(
            VoiceCommandSelection.Selected(marker, mapOf("type" to "Hostile", "title" to "Gate")),
            VoiceCommandInputParser.select("call a hostile marker named Gate", listOf(marker)),
        )
        assertEquals(
            VoiceCommandSelection.Disabled(marker.copy(enabled = false)),
            VoiceCommandInputParser.select("call a point", listOf(marker.copy(enabled = false))),
        )
        assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("call a point over there", listOf(marker)))
        assertFalse(VoiceCommandInputParser.looksLikeMarkerCommand("call my friend"))
    }

    @Test
    fun unrecognizedMarkerRequestsCannotFallBackToChat() {
        for (utterance in listOf(
            "drop friendly over there",
            "can you drop a friendly for me",
            "please place a pin",
            "drop hostile at me",
        )) {
            assertTrue(VoiceCommandInputParser.looksLikeMarkerCommand(utterance))
            assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select(utterance, emptyList()))
        }
        assertFalse(VoiceCommandInputParser.looksLikeMarkerCommand("drop me a message"))
    }

    @Test
    fun alertRequestsAreRecognizedAsLocalIntent() {
        for (utterance in listOf("call alert label test", "send an alert", "please trigger alert test")) {
            assertTrue(VoiceCommandInputParser.looksLikeAlertCommand(utterance))
        }
        assertFalse(VoiceCommandInputParser.looksLikeAlertCommand("tell me about alerts"))
        assertFalse(VoiceCommandInputParser.looksLikeAlertCommand("send a message"))
    }

    @Test
    fun namedAlertRequiresHostConfirmationAndExactSchema() {
        val command = command("builtin.alerts.start_manual", "WearTAK", "Start manual alert")
            .copy(inputs = listOf(input("type", VoiceCommandValueType.STRING)), confirmationRequired = true)

        assertEquals(
            VoiceCommandSelection.Selected(command, mapOf("type" to "Test")),
            VoiceCommandInputParser.select("Call alert label Test!", listOf(command)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(command, mapOf("type" to "Test")),
            VoiceCommandInputParser.select("Please trigger alert Test", listOf(command)),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("Call alert label Test", listOf(command.copy(confirmationRequired = false))),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("Call alert label Test", listOf(command.copy(inputs = emptyList()))),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("Call alert label", listOf(command)),
        )
    }

    @Test
    fun shortTypedPointCommandsPreserveTypeAndLabel() {
        val command = command("builtin.marker.drop_at_location", "WearTAK", "Drop marker at my location")
            .copy(inputs = listOf(input("type", VoiceCommandValueType.STRING), input("title", VoiceCommandValueType.STRING)))

        for ((utterance, expected) in listOf(
            "drop hostile" to mapOf("type" to "Hostile", "title" to "Point"),
            "drop hostile point at me" to mapOf("type" to "Hostile", "title" to "Point"),
            "drop friendly labeled Pizza" to mapOf("type" to "Friendly", "title" to "Pizza"),
            "place neutral marker named Checkpoint 2" to mapOf("type" to "Neutral", "title" to "Checkpoint 2"),
        )) {
            assertEquals(
                VoiceCommandSelection.Selected(command, expected),
                VoiceCommandInputParser.select(utterance, listOf(command)),
            )
        }
        assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("drop hostile labeled", listOf(command)))
    }

    @Test
    fun selectParsesClearPointAliasesOnlyForClearLastCommand() {
        val clearCommand = command("builtin.marker.clear_last", "WearTAK", "Clear last point")
            .copy(confirmationRequired = true)

        assertEquals(
            VoiceCommandSelection.Selected(clearCommand),
            VoiceCommandInputParser.select("Clear point", listOf(clearCommand)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(clearCommand),
            VoiceCommandInputParser.select("Clear last point!", listOf(clearCommand)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(clearCommand),
            VoiceCommandInputParser.select("Clear recent point", listOf(clearCommand)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(clearCommand),
            VoiceCommandInputParser.select("Clear the most recent point", listOf(clearCommand)),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("Clear recent point", listOf(clearCommand.copy(confirmationRequired = false))),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("Clear last point", listOf(clearCommand.copy(confirmationRequired = false))),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select(
                "Clear point",
                listOf(command("builtin.marker.delete", "WearTAK", "Delete marker")),
            ),
        )
    }

    @Test
    fun labeledPointClearRequiresConfirmedHostCommandAndPreservesTitle() {
        val clear = command("builtin.marker.clear_by_title", "WearTAK", "Clear point by title").copy(
            confirmationRequired = true,
            inputs = listOf(input("title", VoiceCommandValueType.STRING)),
        )
        val last = command("builtin.marker.clear_last", "WearTAK", "Clear last point")
            .copy(confirmationRequired = true)
        assertEquals(
            VoiceCommandSelection.Selected(clear, mapOf("title" to "Pizza")),
            VoiceCommandInputParser.select("Clear point labeled Pizza!", listOf(clear, last)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(clear, mapOf("title" to "Pizza")),
            VoiceCommandInputParser.select("clear point labelled Pizza", listOf(clear, last)),
        )
        for (phrase in listOf("remove the marker named Pizza", "delete point titled Pizza")) {
            assertEquals(
                VoiceCommandSelection.Selected(clear, mapOf("title" to "Pizza")),
                VoiceCommandInputParser.select(phrase, listOf(clear, last)),
            )
            assertEquals(
                VoiceCommandSelection.NotFound,
                VoiceCommandInputParser.select(phrase, listOf(clear.copy(confirmationRequired = false))),
            )
        }
        assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("clear point labeled", listOf(clear, last)))
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("clear point labeled Pizza", listOf(last)),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("clear point labeled Pizza", listOf(clear.copy(confirmationRequired = false))),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("clear point labeled Pizza", listOf(clear.copy(inputs = emptyList()))),
        )
    }

    @Test
    fun navigationPhrasesMatchOnlySupportedHostCommands() {
        val commands = listOf(
            command("builtin.map.open", "WearTAK", "Map"),
            command("builtin.open.chat", "WearTAK", "Chat"),
            command("builtin.open.alerts", "WearTAK", "Alerts"),
            command("builtin.open.marker", "WearTAK", "Marker"),
            command("builtin.open.bloodhound", "WearTAK", "Bloodhound"),
            command("builtin.open.settings", "WearTAK", "Settings"),
            command("builtin.open.plugins", "WearTAK", "Plugins"),
        )
        val phrases = listOf(
            "open the map", "Open chat!", "open alerts", "open points",
            "open bloodhound", "open settings", "open plugins",
        )
        phrases.zip(commands).forEach { (phrase, expected) ->
            assertEquals(VoiceCommandSelection.Selected(expected), VoiceCommandInputParser.select(phrase, commands))
            assertTrue(VoiceCommandInputParser.looksLikeNavigationCommand(phrase))
        }
        assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("open chat", emptyList()))
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("open chat", listOf(commands[1].copy(inputs = listOf(input("room", VoiceCommandValueType.STRING))))),
        )
        assertEquals(
            VoiceCommandSelection.Disabled(commands[1].copy(enabled = false)),
            VoiceCommandInputParser.select("open chat", listOf(commands[1].copy(enabled = false))),
        )
        assertFalse(VoiceCommandInputParser.looksLikeNavigationCommand("send a chat"))
    }

    @Test
    fun mapTargetPhrasesSelectHostCommandsAndPreserveTargetText() {
        val target = input("target", VoiceCommandValueType.STRING)
        val center = command("builtin.map.center_target", "WearTAK", "Center on target")
            .copy(inputs = listOf(target))
        val lock = command("builtin.map.lock_target", "WearTAK", "Lock on target")
            .copy(inputs = listOf(target))

        assertEquals(
            VoiceCommandSelection.Selected(center, mapOf("target" to "Alpha Team 1")),
            VoiceCommandInputParser.select("Could you center on Alpha Team 1?", listOf(center, lock)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(lock, mapOf("target" to "Home Base")),
            VoiceCommandInputParser.select("Lock on Home Base", listOf(center, lock)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(center, mapOf("target" to "Point Alpha")),
            VoiceCommandInputParser.select("Centre on Point Alpha", listOf(center)),
        )
        assertTrue(VoiceCommandInputParser.looksLikeNavigationCommand("Center on Alpha Team 1"))
        assertTrue(VoiceCommandInputParser.looksLikeNavigationCommand("Lock on"))
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("Center on Alpha Team 1", emptyList()),
        )
    }

    @Test
    fun mapTargetPhrasesRejectUnsafeSchemasAndPreserveDisabledState() {
        val center = command("builtin.map.center_target", "WearTAK", "Center on target")
            .copy(inputs = listOf(input("target", VoiceCommandValueType.STRING)))
        assertEquals(
            VoiceCommandSelection.Disabled(center.copy(enabled = false)),
            VoiceCommandInputParser.select("Center on Alpha", listOf(center.copy(enabled = false))),
        )
        val unsafe = listOf(
            center.copy(commandId = "builtin.map.center_on_target"),
            center.copy(confirmationRequired = true),
            center.copy(readOnly = true),
            center.copy(sourcePluginId = "com.example.plugin"),
            center.copy(inputs = listOf(input("target", VoiceCommandValueType.LONG))),
            center.copy(inputs = listOf(input("callsign", VoiceCommandValueType.STRING))),
            center.copy(inputs = emptyList()),
            center.copy(outputs = listOf(input("value", VoiceCommandValueType.STRING))),
        )
        unsafe.forEach {
            assertEquals(
                VoiceCommandSelection.NotFound,
                VoiceCommandInputParser.select("Center on Alpha", listOf(it)),
            )
        }
        assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("Center on", listOf(center)))
    }

    @Test
    fun pluginNavigationDoesNotFallBackToChatWhenUnavailable() {
        listOf("open jumpmaster", "open lace", "open mopp", "open sextant", "open tak cad").forEach { phrase ->
            assertTrue(VoiceCommandInputParser.looksLikeNavigationCommand(phrase))
            assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select(phrase, emptyList()))
        }
    }

    @Test
    fun pluginNavigationMatchesHostEntriesAndRejectsAmbiguousOrUnsafeCommands() {
        val names = listOf("Jumpmaster", "LACE", "MOPP", "Sextant", "TAK CAD")
        val commands = names.mapIndexed { index, name ->
            command("plugin.open.${index.toString().repeat(64)}", "WearTAK", "Open WearTAK-Plugin-$name Dev")
                .copy(sourcePluginId = "com.example.plugin$index")
        }
        names.zip(commands).forEach { (name, expected) ->
            assertEquals(
                VoiceCommandSelection.Selected(expected),
                VoiceCommandInputParser.select("open $name", commands),
            )
        }
        val sextant = commands[3]
        val release = sextant.copy(commandId = "plugin.open.${"f".repeat(64)}",
            label = "Open Sextant", sourcePluginId = "com.example.sextant")
        assertEquals(
            VoiceCommandSelection.Ambiguous(listOf(sextant, release)),
            VoiceCommandInputParser.select("open sextant", listOf(sextant, release)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(sextant),
            VoiceCommandInputParser.select("open sextant dev", listOf(sextant, release)),
        )
        assertEquals(
            VoiceCommandSelection.Selected(release),
            VoiceCommandInputParser.select("open sextant release", listOf(sextant, release)),
        )
        assertEquals(
            VoiceCommandSelection.Disabled(sextant.copy(enabled = false)),
            VoiceCommandInputParser.select("open sextant", listOf(sextant.copy(enabled = false))),
        )
        listOf(
            sextant.copy(commandId = "other.command", label = "Open Sextant"),
            sextant.copy(sourcePluginId = null),
            sextant.copy(confirmationRequired = true),
            sextant.copy(inputs = listOf(input("value", VoiceCommandValueType.STRING))),
        ).forEach { unsafe ->
            assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("open sextant", listOf(unsafe)))
        }
    }

    @Test
    fun pluginNavigationUsesAvailableHostLabelsRatherThanFixedPluginNames() {
        val plugin = command("plugin.open.${"a".repeat(64)}", "WearTAK", "Open WearTAK-Plugin-Example Tool")
            .copy(sourcePluginId = "com.example.tool")
        for (phrase in listOf("open example tool", "open the example tool plugin")) {
            assertEquals(VoiceCommandSelection.Selected(plugin), VoiceCommandInputParser.select(phrase, listOf(plugin)))
        }
        assertEquals(VoiceCommandSelection.NotFound, VoiceCommandInputParser.select("open example tool", emptyList()))
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select("open example tool", listOf(plugin.copy(confirmationRequired = true))),
        )
        val chat = command("builtin.open.chat", "WearTAK", "Chat")
        val chatPlugin = plugin.copy(label = "Open Chat")
        assertEquals(VoiceCommandSelection.Selected(chat), VoiceCommandInputParser.select("open chat", listOf(chat, chatPlugin)))
    }

    @Test
    fun markerDropUtteranceRequiresSupportedTypeAndNonEmptyTitle() {
        val command = command("builtin.marker.drop_at_location", "WearTAK", "Drop marker at my location")
            .copy(inputs = listOf(
                input("type", VoiceCommandValueType.STRING),
                input("title", VoiceCommandValueType.STRING),
            ))

        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select(
                "Drop Air Defense 2525D at my location with title Pizza",
                listOf(command),
            ),
        )
        assertEquals(
            VoiceCommandSelection.NotFound,
            VoiceCommandInputParser.select(
                "Drop Friendly 2525D at my location with title",
                listOf(command),
            ),
        )
    }

    @Test
    fun parseInputPreservesStringsAndParsesBooleanAndNumericValuesStrictly() {
        assertEquals(
            "Rally at checkpoint 3",
            VoiceCommandInputParser.parseInput(
                " Rally at checkpoint 3 ",
                input("message", VoiceCommandValueType.STRING),
            ),
        )
        assertEquals(true, VoiceCommandInputParser.parseInput("yes", input("enabled", VoiceCommandValueType.BOOLEAN)))
        assertEquals(false, VoiceCommandInputParser.parseInput("false", input("enabled", VoiceCommandValueType.BOOLEAN)))
        assertEquals(42L, VoiceCommandInputParser.parseInput("42", input("count", VoiceCommandValueType.LONG)))
        assertEquals(1.25, VoiceCommandInputParser.parseInput("1.25", input("distance", VoiceCommandValueType.DOUBLE)))
        assertNull(VoiceCommandInputParser.parseInput("42.0", input("count", VoiceCommandValueType.LONG)))
        assertNull(VoiceCommandInputParser.parseInput("NaN", input("distance", VoiceCommandValueType.DOUBLE)))
    }

    private fun command(id: String, source: String, label: String) = VoiceCommandSpec(
        commandId = id,
        sourceLabel = source,
        label = label,
        inputs = emptyList(),
    )

    private fun input(name: String, type: VoiceCommandValueType) = VoiceCommandInputSpec(
        name = name,
        label = name,
        valueType = type,
        required = true,
    )
}
