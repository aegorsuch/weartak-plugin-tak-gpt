package com.weartak.plugin.takgpt

import java.util.Locale

enum class LocalVoiceCommand {
    LIST_LOCAL_COMMANDS,
    OPEN_MAP,
    DROP_FRIENDLY_AT_LOCATION,
}

object LocalVoiceCommandParser {
    fun parse(text: String): LocalVoiceCommand? {
        val normalized = text
            .trim()
            .lowercase(Locale.ROOT)
            .replace(Regex("\\s+"), " ")
            .trimEnd('.', '!', '?')

        return when (normalized) {
            "list local commands", "show local commands" -> LocalVoiceCommand.LIST_LOCAL_COMMANDS
            "open map", "open the map" -> LocalVoiceCommand.OPEN_MAP
            "drop friendly at my location" -> LocalVoiceCommand.DROP_FRIENDLY_AT_LOCATION
            else -> null
        }
    }
}
