package com.weartak.plugin.takgpt

import android.app.PendingIntent
import android.os.Build
import android.os.RemoteException
import android.os.SystemClock
import com.weartak.plugin.sdk.commands.confirmation.v1.IVoiceCommandConfirmationHostV1
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandConfirmationContractV1 as Confirmation
import com.weartak.plugin.sdk.commands.confirmation.v1.VoiceCommandConfirmationValidatorV1
import com.weartak.plugin.sdk.commands.v1.IVoiceCommandHostV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandArgumentSpecV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandContractV1 as Contract
import com.weartak.plugin.sdk.commands.v1.VoiceCommandRequestV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandResultV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandV1
import com.weartak.plugin.sdk.commands.v1.VoiceCommandValidatorV1
import com.weartak.plugin.sdk.validation.ContractValidationResult

data class VoiceCommandCatalogSnapshot(
    val revision: String,
    val commands: List<VoiceCommandV1>,
) {
    fun localSpecs(): List<VoiceCommandSpec> = commands.mapNotNull { command ->
        val inputs = command.arguments.mapNotNull(VoiceCommandArgumentSpecV1::toLocalSpec)
        val outputs = command.outputs.mapNotNull(VoiceCommandArgumentSpecV1::toLocalSpec)
        if (inputs.size != command.arguments.size || outputs.size != command.outputs.size) {
            return@mapNotNull null
        }
        VoiceCommandSpec(
            commandId = command.commandId,
            sourceLabel = command.sourceLabel,
            label = command.label,
            inputs = inputs,
            enabled = command.enabled,
            confirmationRequired = command.confirmationRequired,
            readOnly = command.readOnly,
            outputs = outputs,
            sourcePluginId = command.sourcePluginId,
        )
    }

    fun command(commandId: String): VoiceCommandV1? =
        commands.singleOrNull { it.commandId == commandId }
}

sealed class VoiceCommandCatalogLoad {
    data class Ready(val snapshot: VoiceCommandCatalogSnapshot) : VoiceCommandCatalogLoad()
    data class Failed(val code: Int?, val message: String) : VoiceCommandCatalogLoad()
}

sealed class VoiceCommandInvocation {
    data class Completed(val result: VoiceCommandResultV1) : VoiceCommandInvocation()
    data class ConfirmationRequired(val pendingIntent: PendingIntent, val expiresAt: Long) : VoiceCommandInvocation() {
        override fun toString(): String = "ConfirmationRequired(capability=[redacted])"
    }
    data class Failed(val message: String, val outcomeUnknown: Boolean = false) : VoiceCommandInvocation()
}

class VoiceCommandClient(
    private val host: IVoiceCommandHostV1,
    private val confirmationHost: IVoiceCommandConfirmationHostV1?,
    private val hostPackageName: String?,
    private val hostUid: Int?,
) {
    @Volatile
    private var uncertainInvocation = false
    private var contextEnabled = false

    @Synchronized
    fun loadCatalog(shouldContinue: () -> Boolean = { true }): VoiceCommandCatalogLoad {
        enableInContext(shouldContinue)?.let { return VoiceCommandCatalogLoad.Failed(null, it) }
        val commands = mutableListOf<VoiceCommandV1>()
        val cursors = mutableSetOf<String>()
        var revision: String? = null
        var cursor: String? = null

        repeat(MAX_CATALOG_PAGES) {
            if (!shouldContinue()) return VoiceCommandCatalogLoad.Failed(null, "Command cancelled before catalog access.")
            val page = try {
                host.getCatalog(cursor)
            } catch (ex: RemoteException) {
                return VoiceCommandCatalogLoad.Failed(
                    null,
                    "WearTAK command catalog connection failed: ${ex.message ?: "remote error"}",
                )
            }
            when (val validation = VoiceCommandValidatorV1.validateCatalog(page)) {
                is ContractValidationResult.Err -> {
                    return VoiceCommandCatalogLoad.Failed(
                        null,
                        "WearTAK returned an invalid command catalog: ${validation.issues.joinToString { it.message }}",
                    )
                }
                is ContractValidationResult.Ok -> Unit
            }
            if (page.code != Contract.OK) {
                return VoiceCommandCatalogLoad.Failed(
                    page.code,
                    page.messageForFailure(),
                )
            }
            val pageRevision = requireNotNull(page.revision)
            if (revision != null && revision != pageRevision) {
                return VoiceCommandCatalogLoad.Failed(
                    Contract.STALE_CATALOG,
                    "WearTAK command catalog changed while loading; try again.",
                )
            }
            revision = pageRevision
            if (commands.size + page.commands.size > MAX_CATALOG_COMMANDS) {
                return VoiceCommandCatalogLoad.Failed(
                    null,
                    "WearTAK command catalog exceeds supported size.",
                )
            }
            val knownIds = commands.asSequence().map { it.commandId }.toHashSet()
            if (page.commands.any { it.commandId in knownIds }) {
                return VoiceCommandCatalogLoad.Failed(null, "WearTAK returned duplicate command IDs across pages.")
            }
            commands.addAll(page.commands)

            val nextCursor = page.nextCursor
            if (nextCursor == null) {
                val usable = mutableListOf<VoiceCommandV1>()
                for (command in commands) {
                    if (!shouldContinue()) return VoiceCommandCatalogLoad.Failed(null, "Command cancelled before policy access.")
                    if (!command.enabled) {
                        usable.add(command)
                        continue
                    }
                    when (val policy = policyFor(command, requireNotNull(revision))) {
                        is PolicyCheck.Allowed -> usable.add(command)
                        PolicyCheck.Unclassified -> Unit
                        is PolicyCheck.Failed -> return VoiceCommandCatalogLoad.Failed(null, policy.message)
                    }
                }
                return VoiceCommandCatalogLoad.Ready(
                    VoiceCommandCatalogSnapshot(requireNotNull(revision), usable),
                )
            }
            if (!cursors.add(nextCursor)) {
                return VoiceCommandCatalogLoad.Failed(null, "WearTAK returned a repeated catalog cursor.")
            }
            cursor = nextCursor
        }
        return VoiceCommandCatalogLoad.Failed(null, "WearTAK command catalog exceeds supported page count.")
    }

    @Synchronized
    fun invoke(
        request: VoiceCommandRequestV1,
        command: VoiceCommandV1,
        shouldContinue: () -> Boolean = { true },
    ): VoiceCommandInvocation {
        if (uncertainInvocation) {
            return VoiceCommandInvocation.Failed(
                "Previous command outcome is unknown. Reconnect WearTAK before invoking another local command.",
                outcomeUnknown = true,
            )
        }
        when (val validation = VoiceCommandValidatorV1.validateRequest(request)) {
            is ContractValidationResult.Err -> {
                return VoiceCommandInvocation.Failed(
                    "Invalid local command request: ${validation.issues.joinToString { it.message }}",
                )
            }
            is ContractValidationResult.Ok -> Unit
        }
        when (val validation = VoiceCommandValidatorV1.validateCommand(command)) {
            is ContractValidationResult.Err -> {
                return VoiceCommandInvocation.Failed(
                    "Invalid local command: ${validation.issues.joinToString { it.message }}",
                )
            }
            is ContractValidationResult.Ok -> Unit
        }
        if (request.commandId != command.commandId || !command.enabled || !matchesInputs(request, command)) {
            return VoiceCommandInvocation.Failed("Local command inputs do not match the current command schema.")
        }
        enableInContext(shouldContinue)?.let { return VoiceCommandInvocation.Failed(it) }
        when (val policy = policyFor(command, request.catalogRevision)) {
            is PolicyCheck.Allowed -> Unit
            PolicyCheck.Unclassified -> return VoiceCommandInvocation.Failed("WearTAK cannot classify this command safely.")
            is PolicyCheck.Failed -> return VoiceCommandInvocation.Failed(policy.message)
        }
        if (!shouldContinue()) return VoiceCommandInvocation.Failed("Command cancelled before dispatch.")

        val result = try {
            host.invoke(request)
        } catch (_: RemoteException) {
            uncertainInvocation = true
            return VoiceCommandInvocation.Failed(
                "Command outcome is unknown after WearTAK connection failed. Do not retry automatically.",
                outcomeUnknown = true,
            )
        }
        when (val validation = VoiceCommandValidatorV1.validateResult(result, request, command)) {
            is ContractValidationResult.Err -> {
                uncertainInvocation = true
                return VoiceCommandInvocation.Failed(
                    "WearTAK returned an invalid command result; outcome is unknown. Do not retry.",
                    outcomeUnknown = true,
                )
            }
            is ContractValidationResult.Ok -> Unit
        }
        if (result.code == Contract.OUTCOME_UNKNOWN) uncertainInvocation = true
        if (result.code == Contract.CONFIRMATION_REQUIRED) {
            if (!command.confirmationRequired) {
                return VoiceCommandInvocation.Failed("WearTAK returned an unexpected confirmation requirement.")
            }
            val extension = requireNotNull(confirmationHost)
            val launch = try {
                extension.getLaunch(request.requestId)
            } catch (_: RemoteException) {
                return VoiceCommandInvocation.Failed("WearTAK confirmation is unavailable; command was not approved.")
            }
            val packageName = hostPackageName
                ?: return VoiceCommandInvocation.Failed("WearTAK host identity is unavailable.")
            val uid = hostUid ?: return VoiceCommandInvocation.Failed("WearTAK host identity is unavailable.")
            when (VoiceCommandConfirmationValidatorV1.validateLaunch(
                launch, request, packageName, uid, SystemClock.elapsedRealtime(),
            )) {
                is ContractValidationResult.Err ->
                    return VoiceCommandInvocation.Failed("WearTAK returned an invalid confirmation; command was not approved.")
                is ContractValidationResult.Ok -> Unit
            }
            if (launch.code != Confirmation.OK) {
                return VoiceCommandInvocation.Failed("WearTAK confirmation is unavailable (code ${launch.code}).")
            }
            return VoiceCommandInvocation.ConfirmationRequired(
                requireNotNull(launch.pendingIntent), launch.expiresAtElapsedRealtimeMillis,
            )
        }
        return VoiceCommandInvocation.Completed(result)
    }

    private fun enableInContext(shouldContinue: () -> Boolean): String? {
        if (!shouldContinue()) return "Command cancelled because TAK GPT is not in the foreground."
        if (contextEnabled) return null
        if (Build.VERSION.SDK_INT < Confirmation.MIN_LAUNCH_API) {
            return "In-screen confirmations require Android 12 or newer."
        }
        val extension = confirmationHost
            ?: return "WearTAK does not support in-screen command confirmations."
        for (attempt in 0..MAX_INACTIVE_RETRIES) {
            if (!shouldContinue()) return "Command cancelled because TAK GPT is not in the foreground."
            val code = try {
                extension.enableInContext()
            } catch (_: RemoteException) {
                return "WearTAK confirmation connection failed."
            }
            if (code == Confirmation.OK) {
                contextEnabled = true
                return null
            }
            if (code != Confirmation.INACTIVE || attempt == MAX_INACTIVE_RETRIES) {
                return "WearTAK in-screen confirmations unavailable (code $code)."
            }
            if (!shouldContinue()) return "Command cancelled because TAK GPT is not in the foreground."
            try {
                Thread.sleep(INACTIVE_RETRY_DELAY_MS shl attempt)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return "WearTAK confirmation setup interrupted."
            }
        }
        return "WearTAK in-screen confirmations unavailable."
    }

    private sealed class PolicyCheck {
        data object Allowed : PolicyCheck()
        data object Unclassified : PolicyCheck()
        data class Failed(val message: String) : PolicyCheck()
    }

    private fun policyFor(command: VoiceCommandV1, revision: String): PolicyCheck {
        val policy = try {
            requireNotNull(confirmationHost).getPolicy(command.commandId, revision)
        } catch (_: RemoteException) {
            return PolicyCheck.Failed("WearTAK command policy connection failed.")
        }
        when (VoiceCommandConfirmationValidatorV1.validatePolicy(policy, command, revision)) {
            is ContractValidationResult.Err -> return PolicyCheck.Failed("WearTAK returned an invalid command policy.")
            is ContractValidationResult.Ok -> Unit
        }
        return when (policy.code) {
            Confirmation.OK -> PolicyCheck.Allowed
            Confirmation.UNCLASSIFIED -> PolicyCheck.Unclassified
            else -> PolicyCheck.Failed("WearTAK command policy unavailable (code ${policy.code}).")
        }
    }

    private fun matchesInputs(request: VoiceCommandRequestV1, command: VoiceCommandV1): Boolean {
        val provided = request.arguments.associateBy { it.name }
        val schema = command.arguments.associateBy { it.name }
        return command.arguments.none { it.required && it.name !in provided } &&
            request.arguments.all { schema[it.name]?.type == it.type }
    }

    private companion object {
        const val MAX_CATALOG_PAGES = 32
        const val MAX_CATALOG_COMMANDS = 1024
        const val MAX_INACTIVE_RETRIES = 3
        const val INACTIVE_RETRY_DELAY_MS = 100L
    }
}

private fun VoiceCommandArgumentSpecV1.toLocalSpec(): VoiceCommandInputSpec? {
    val valueType = when (type) {
        Contract.TYPE_STRING -> VoiceCommandValueType.STRING
        Contract.TYPE_BOOLEAN -> VoiceCommandValueType.BOOLEAN
        Contract.TYPE_LONG -> VoiceCommandValueType.LONG
        Contract.TYPE_DOUBLE -> VoiceCommandValueType.DOUBLE
        else -> return null
    }
    return VoiceCommandInputSpec(name, label, valueType, required)
}

private fun com.weartak.plugin.sdk.commands.v1.VoiceCommandCatalogV1.messageForFailure(): String =
    when (code) {
        Contract.UNSUPPORTED -> "WearTAK does not support local commands."
        Contract.UNAUTHORIZED -> "WearTAK denied access to local commands."
        Contract.INACTIVE -> "WearTAK is not active."
        Contract.STALE_CATALOG -> "WearTAK command catalog changed; try again."
        Contract.BUSY -> "WearTAK is busy; try again."
        Contract.FAILED -> "WearTAK could not load local commands."
        else -> "WearTAK returned command catalog error $code."
    }
