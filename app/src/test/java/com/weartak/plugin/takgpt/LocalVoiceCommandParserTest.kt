package com.weartak.plugin.takgpt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class LocalVoiceCommandParserTest {
    @Test
    fun parse_recognizesOnlySupportedLocalCommands() {
        assertEquals(
            LocalVoiceCommand.LIST_LOCAL_COMMANDS,
            LocalVoiceCommandParser.parse("Show local commands"),
        )
        assertEquals(
            LocalVoiceCommand.OPEN_MAP,
            LocalVoiceCommandParser.parse("  Open the Map! "),
        )
        assertEquals(
            LocalVoiceCommand.DROP_FRIENDLY_AT_LOCATION,
            LocalVoiceCommandParser.parse("Drop Friendly at my location"),
        )
        assertNull(LocalVoiceCommandParser.parse("Tell TAK GPT to open map"))
    }

    @Test
    fun parse_recognizesCommandDiscoveryPhrasesWithoutCapturingOtherQuestions() {
        for (phrase in listOf(
            "List commands",
            "Show commands!",
            "What commands are available?",
            "What can I say?",
        )) {
            assertEquals(LocalVoiceCommand.LIST_LOCAL_COMMANDS, LocalVoiceCommandParser.parse(phrase))
        }
        assertNull(LocalVoiceCommandParser.parse("What can I say to my friend?"))
    }
}
