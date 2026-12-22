package com.weartak.plugin.takgpt

import java.util.Locale

enum class VoiceCommandValueType {
    STRING,
    BOOLEAN,
    LONG,
    DOUBLE,
}

data class VoiceCommandInputSpec(
    val name: String,
    val label: String,
    val valueType: VoiceCommandValueType,
    val required: Boolean,
)

data class VoiceCommandSpec(
    val commandId: String,
    val sourceLabel: String,
    val label: String,
    val inputs: List<VoiceCommandInputSpec>,
    val enabled: Boolean = true,
    val confirmationRequired: Boolean = false,
    val readOnly: Boolean = false,
    val outputs: List<VoiceCommandInputSpec> = emptyList(),
    val sourcePluginId: String? = null,
)

sealed class VoiceCommandSelection {
    data object NotFound : VoiceCommandSelection()
    data class Selected(
        val command: VoiceCommandSpec,
        val prefilledInputs: Map<String, Any> = emptyMap(),
    ) : VoiceCommandSelection()
    data class Disabled(val command: VoiceCommandSpec) : VoiceCommandSelection()
    data class Ambiguous(val commands: List<VoiceCommandSpec>) : VoiceCommandSelection()
}

object VoiceCommandInputParser {
    fun looksLikeMarkerCommand(text: String): Boolean =
        MARKER_INTENT.matches(normalize(text))

    fun looksLikeAlertCommand(text: String): Boolean =
        ALERT_INTENT.matches(normalize(text))

    fun looksLikeNavigationCommand(text: String): Boolean =
        navigationCommandId(normalize(text)) != null ||
            PLUGIN_NAVIGATION_UTTERANCE.matches(normalize(text)) ||
            MAP_TARGET_INTENT.matches(normalize(text))

    fun looksLikeReadOnlyQuery(text: String): Boolean =
        readOnlyQueryCommandId(normalize(text)) != null

    fun select(text: String, commands: List<VoiceCommandSpec>): VoiceCommandSelection {
        val utterance = normalize(text)
        if (utterance.isEmpty()) return VoiceCommandSelection.NotFound

        if (MAP_TARGET_INTENT.matches(utterance)) {
            return selection(commands.mapNotNull { command ->
                mapTargetInputs(text, command)?.let { command to it }
            })
        }

        val pluginNavigation = PLUGIN_NAVIGATION_UTTERANCE.matchEntire(utterance)
        if (pluginNavigation != null && navigationCommandId(utterance) == null) {
            val requested = pluginName(pluginNavigation.groupValues[1])
            val edition = pluginNavigation.groupValues[2]
            val candidates = commands.filter { command ->
                normalize(command.label).startsWith("open ") &&
                    pluginName(normalize(command.label)) == requested
            }
            val matches = candidates.filter { command ->
                PLUGIN_OPEN_COMMAND_ID.matches(command.commandId) &&
                    !command.sourcePluginId.isNullOrBlank() &&
                    safeNavigation(command) &&
                    (edition.isEmpty() || (edition == "dev") == isDevPlugin(command))
            }
            if (candidates.isNotEmpty()) return selection(matches.map { it to emptyMap() })
        }

        val directMatches = commands.filter { command ->
            val label = normalize(command.label)
            val sourceAndLabel = normalize("${command.sourceLabel} ${command.label}")
            (utterance == label || utterance == sourceAndLabel) &&
                (navigationCommandId(utterance) == null || command.sourcePluginId == null) &&
                (command.commandId !in MARKER_CLEAR_LAST_COMMAND_IDS || safeMarkerClearLast(command)) &&
                (command.commandId != MARKER_CLEAR_BY_TITLE_COMMAND_ID || safeMarkerClearByTitle(command)) &&
                (command.commandId !in NAVIGATION_COMMAND_IDS || safeNavigation(command)) &&
                (command.commandId !in READ_ONLY_QUERY_OUTPUT_TYPES || safeReadOnlyQuery(command))
        }
        val matches = if (directMatches.isNotEmpty()) {
            directMatches.map { it to emptyMap<String, Any>() }
        } else {
            commands.mapNotNull { command ->
                markerDropInputs(text, command)?.let { command to it }
                    ?: markerClearInputs(text, command)?.let { command to it }
                    ?: markerClearByTitleInputs(text, command)?.let { command to it }
                    ?: navigationInputs(utterance, command)?.let { command to it }
                    ?: readOnlyQueryInputs(utterance, command)?.let { command to it }
                    ?: alertInputs(text, command)?.let { command to it }
            }
        }
        return selection(matches)
    }

    private fun selection(matches: List<Pair<VoiceCommandSpec, Map<String, Any>>>): VoiceCommandSelection =
        when (matches.size) {
            0 -> VoiceCommandSelection.NotFound
            1 -> matches.single().let {
                val (command, inputs) = it
                if (command.enabled) VoiceCommandSelection.Selected(command, inputs)
                else VoiceCommandSelection.Disabled(command)
            }
            else -> VoiceCommandSelection.Ambiguous(matches.map { it.first })
        }

    fun parseInput(text: String, input: VoiceCommandInputSpec): Any? {
        val value = text.trim()
        if (value.isEmpty()) return null

        return when (input.valueType) {
            VoiceCommandValueType.STRING -> value
            VoiceCommandValueType.BOOLEAN -> when (value.lowercase(Locale.ROOT)) {
                "true", "yes" -> true
                "false", "no" -> false
                else -> null
            }
            VoiceCommandValueType.LONG -> value.toLongOrNull()
            VoiceCommandValueType.DOUBLE -> value.toDoubleOrNull()?.takeIf { it.isFinite() }
        }
    }

    private fun normalize(text: String): String = text
        .trim()
        .lowercase(Locale.ROOT)
        .replace(Regex("\\s+"), " ")
        .trimEnd('.', '!', '?')

    private fun markerDropInputs(text: String, command: VoiceCommandSpec): Map<String, Any>? {
        if (command.commandId !in MARKER_DROP_COMMAND_IDS) return null
        if (command.inputs.none { it.name == "type" && it.required } ||
            command.inputs.none { it.name == "title" && it.required }
        ) return null

        val utterance = text.trim()
        val match = MARKER_DROP_UTTERANCE.matchEntire(utterance)
        val pointMatch = MARKER_DROP_2525D_POINT_UTTERANCE.matchEntire(utterance)
        val shortMatch = SHORT_TYPED_POINT_DROP.matchEntire(utterance.trimEnd('.', '!', '?'))
        val simplePoint = SIMPLE_POINT_DROP.matches(normalize(utterance))
        if (match == null && pointMatch == null && shortMatch == null && !simplePoint) return null

        val typeText = match?.groupValues?.get(1) ?: shortMatch?.groupValues?.get(1) ?: "friendly"
        val title = (match?.groupValues?.get(2) ?: pointMatch?.groupValues?.get(1)
            ?: shortMatch?.groupValues?.get(2)?.takeIf(String::isNotBlank) ?: "Point")
            ?.trim()
            ?.trimEnd('.', '!', '?')
            ?: return null
        if (title.isBlank()) return null

        val markerType = when (typeText.lowercase(Locale.ROOT)) {
            "friendly" -> "Friendly"
            "unknown" -> "Unknown"
            "hostile" -> "Hostile"
            "neutral" -> "Neutral"
            else -> return null
        }
        return mapOf("type" to markerType, "title" to title)
    }

    private fun markerClearInputs(text: String, command: VoiceCommandSpec): Map<String, Any>? {
        if (command.commandId !in MARKER_CLEAR_LAST_COMMAND_IDS || !safeMarkerClearLast(command)) return null
        return if (MARKER_CLEAR_LAST_UTTERANCE.matches(normalize(text))) emptyMap() else null
    }

    private fun safeMarkerClearLast(command: VoiceCommandSpec): Boolean =
        command.inputs.isEmpty() && command.confirmationRequired && !command.readOnly

    private fun markerClearByTitleInputs(text: String, command: VoiceCommandSpec): Map<String, Any>? {
        if (command.commandId != MARKER_CLEAR_BY_TITLE_COMMAND_ID || !safeMarkerClearByTitle(command)) return null
        val match = MARKER_CLEAR_BY_TITLE_UTTERANCE.matchEntire(text.trim()) ?: return null
        val title = match.groupValues[1].trim().trimEnd('.', '!', '?').trim()
        if (title.isBlank()) return null
        return mapOf("title" to title)
    }

    private fun safeMarkerClearByTitle(command: VoiceCommandSpec): Boolean =
        command.confirmationRequired && !command.readOnly && command.inputs.size == 1 &&
            command.inputs.single().let {
                it.name == "title" && it.required && it.valueType == VoiceCommandValueType.STRING
            }

    private fun navigationInputs(utterance: String, command: VoiceCommandSpec): Map<String, Any>? =
        if (navigationCommandId(utterance) == command.commandId && safeNavigation(command)) emptyMap() else null

    private fun safeNavigation(command: VoiceCommandSpec): Boolean =
        command.inputs.isEmpty() && !command.readOnly && !command.confirmationRequired

    private fun mapTargetInputs(text: String, command: VoiceCommandSpec): Map<String, Any>? {
        val match = MAP_TARGET_UTTERANCE.matchEntire(text.trim()) ?: return null
        val commandId = when (match.groupValues[1].lowercase(Locale.ROOT)) {
            "center", "centre" -> "builtin.map.center_target"
            "lock" -> "builtin.map.lock_target"
            else -> return null
        }
        if (command.commandId != commandId || command.sourcePluginId != null ||
            command.readOnly || command.confirmationRequired || command.outputs.isNotEmpty() ||
            command.inputs.size != 1
        ) return null
        val input = command.inputs.single()
        if (input.name != "target" || !input.required || input.valueType != VoiceCommandValueType.STRING) return null
        val target = match.groupValues[2].trim().trimEnd('.', '!', '?').trim()
        if (target.isBlank()) return null
        return mapOf("target" to target)
    }

    private fun readOnlyQueryInputs(utterance: String, command: VoiceCommandSpec): Map<String, Any>? {
        val commandId = readOnlyQueryCommandId(utterance) ?: return null
        return if (command.commandId == commandId && safeReadOnlyQuery(command)) emptyMap() else null
    }

    private fun safeReadOnlyQuery(command: VoiceCommandSpec): Boolean {
        val outputType = READ_ONLY_QUERY_OUTPUT_TYPES[command.commandId] ?: return false
        if (command.sourcePluginId != null || !command.readOnly || command.confirmationRequired ||
            command.inputs.isNotEmpty() || command.outputs.size != 1
        ) return false
        val output = command.outputs.single()
        return output.name == "value" && output.required && output.valueType == outputType
    }

    private fun readOnlyQueryCommandId(utterance: String): String? =
        when (utterance) {
            "what time is it", "what is the time", "what's the time", "whats the time",
            "what is the local time", "what's the local time", "whats the local time",
            "what time is it locally", "local time" ->
                "builtin.query.time_local"
            "what is utc time", "what is the utc time", "what time is it in utc",
            "what is zulu time", "what is the zulu time", "what time is it in zulu",
            "what is the time in utc", "what's the time in utc", "whats the time in utc",
            "what is the time in zulu", "what's the time in zulu", "whats the time in zulu",
            "utc time", "zulu time" ->
                "builtin.query.time_utc"
            "current route target point", "what is the current route target point",
            "what is my current route target point", "what is my route target point",
            "what's my route target point", "whats my route target point" -> "builtin.query.route_point"
            "total route points", "route point count", "what is the route point count",
            "how many points are in the route", "how many points are in my route",
            "how many route points" -> "builtin.query.route_point_count"
            else -> null
        }

    private fun pluginName(label: String): String =
        label.replace("-", " ").removePrefix("open ").removePrefix("the ")
            .removePrefix("weartak plugin ").removeSuffix(" dev").removeSuffix(" release")
            .removeSuffix(" plugin")
            .replace(" ", "")

    private fun isDevPlugin(command: VoiceCommandSpec): Boolean =
        command.sourcePluginId?.endsWith(".dev", ignoreCase = true) == true ||
            normalize(command.label).endsWith(" dev")

    private fun navigationCommandId(utterance: String): String? {
        val screen = NAVIGATION_UTTERANCE.matchEntire(utterance)?.groupValues?.get(1) ?: return null
        return when (screen) {
            "map" -> "builtin.map.open"
            "chat", "chats" -> "builtin.open.chat"
            "alert", "alerts" -> "builtin.open.alerts"
            "marker", "markers", "points" -> "builtin.open.marker"
            "bloodhound" -> "builtin.open.bloodhound"
            "settings" -> "builtin.open.settings"
            "plugin", "plugins" -> "builtin.open.plugins"
            else -> null
        }
    }

    private fun alertInputs(text: String, command: VoiceCommandSpec): Map<String, Any>? {
        if (command.commandId != "builtin.alerts.start_manual" || !command.confirmationRequired ||
            command.readOnly || command.inputs.size != 1 ||
            command.inputs.single().let { it.name != "type" || !it.required || it.valueType != VoiceCommandValueType.STRING }
        ) return null
        val match = ALERT_LABEL_UTTERANCE.matchEntire(text.trim()) ?: return null
        val label = match.groupValues[1].trim().trimEnd('.', '!', '?').trim()
        if (label.isBlank() || label.equals("label", ignoreCase = true)) return null
        return mapOf("type" to label)
    }

    private val MARKER_DROP_COMMAND_IDS = setOf(
        "builtin.marker.drop_at_location",
        "builtin.marker.drop_friendly_at_location",
        "marker.drop_at_location",
        "marker.drop_friendly_at_location",
    )
    private val READ_ONLY_QUERY_OUTPUT_TYPES = mapOf(
        "builtin.query.time_local" to VoiceCommandValueType.STRING,
        "builtin.query.time_utc" to VoiceCommandValueType.STRING,
        "builtin.query.route_point" to VoiceCommandValueType.LONG,
        "builtin.query.route_point_count" to VoiceCommandValueType.LONG,
    )
    private val MARKER_CLEAR_LAST_COMMAND_IDS = setOf(
        "builtin.marker.clear_last",
        "marker.clear_last",
    )
    private const val MARKER_CLEAR_BY_TITLE_COMMAND_ID = "builtin.marker.clear_by_title"
    private val NAVIGATION_COMMAND_IDS = setOf(
        "builtin.map.open", "builtin.open.chat", "builtin.open.alerts", "builtin.open.marker",
        "builtin.open.bloodhound", "builtin.open.settings", "builtin.open.plugins",
    )
    private val NAVIGATION_UTTERANCE = Regex(
        """open\s+(?:the\s+)?(map|chat|chats|alert|alerts|marker|markers|points|bloodhound|settings|plugin|plugins)""",
    )
    private val MAP_TARGET_UTTERANCE = Regex(
        """(?:(?:please|can you|could you|would you)\s+)?(center|centre|lock)\s+(?:the\s+)?(?:map\s+)?on\s+(.+)""",
        RegexOption.IGNORE_CASE,
    )
    private val MAP_TARGET_INTENT = Regex(
        """(?:(?:please|can you|could you|would you)\s+)?(?:center|centre|lock)\s+(?:the\s+)?(?:map\s+)?on(?:\s+.*)?""",
    )
    private val PLUGIN_NAVIGATION_UTTERANCE = Regex(
        """open\s+(?:the\s+)?(.+?)(?:\s+(dev|release))?""",
    )
    private val PLUGIN_OPEN_COMMAND_ID = Regex("""plugin\.open\.[0-9a-f]{64}""")
    private val MARKER_DROP_UTTERANCE = Regex(
        """drop\s+(friendly|unknown|hostile|neutral)(?:\s+2525d)?\s+at\s+my\s+location\s+with\s+title\s+(.+)""",
        RegexOption.IGNORE_CASE,
    )
    private val MARKER_DROP_2525D_POINT_UTTERANCE = Regex(
        """drop\s+2525d\s+point\s+at\s+my\s+location\s+with\s+title\s+(.+)""",
        RegexOption.IGNORE_CASE,
    )
    private val MARKER_CLEAR_LAST_UTTERANCE = Regex("""clear\s+(?:(?:the\s+)?(?:last|recent|most\s+recent)\s+)?point""")
    private val MARKER_CLEAR_BY_TITLE_UTTERANCE = Regex(
        """(?:clear|remove|delete)\s+(?:the\s+)?(?:point|marker)\s+(?:label(?:ed|led)?|named|titled|with\s+(?:title|label))\s+(.+)""",
        RegexOption.IGNORE_CASE,
    )
    private val SIMPLE_POINT_DROP = Regex(
        """(?:(?:please|can you|could you|would you)\s+)?(?:drop|place|call)\s+(?:a\s+)?(?:2525d\s+)?(?:point|marker)(?:\s+(?:at\s+me|at\s+my\s+location))?""",
    )
    private val SHORT_TYPED_POINT_DROP = Regex(
        """(?:(?:please|can you|could you|would you)\s+)?(?:drop|place|call)\s+(?:a\s+)?(friendly|hostile|neutral|unknown)(?:\s+2525d)?(?:\s+(?:point|marker))?(?:\s+(?:at\s+me|at\s+my\s+location))?(?:\s+(?:label(?:ed|led)?|named|titled|with\s+(?:title|label))\s+(.+))?""",
        RegexOption.IGNORE_CASE,
    )
    private val ALERT_LABEL_UTTERANCE = Regex(
        """(?:(?:please|can you|could you|would you)\s+)?(?:call|send|trigger|start|raise|activate)\s+(?:an?\s+)?alert(?:\s+label)?\s+(.+)""",
        RegexOption.IGNORE_CASE,
    )
    private val MARKER_INTENT = Regex(
        """(?:(?:please|can you|could you|would you)\s+)?(?:drop|place|call|clear|remove|delete)\b.*\b(?:point|marker|pin)\b.*|(?:(?:please|can you|could you|would you)\s+)?(?:drop|place|call)\b.*\b(?:friendly|hostile|neutral|unknown)\b.*""",
    )
    private val ALERT_INTENT = Regex(
        """(?:(?:please|can you|could you|would you)\s+)?(?:call|send|trigger|start|raise|activate)\s+(?:an?\s+)?alert\b.*""",
    )
}
