package com.weartak.plugin.takgpt

object HostTarget {
    val hostPackageName: String?
        get() = com.weartak.plugin.template.service.TemplatePluginRuntime.currentSnapshot().hostPackageName
}
