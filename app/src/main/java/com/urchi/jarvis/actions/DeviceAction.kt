package com.urchi.jarvis.actions

/** LOW runs right away; CONFIRM shows an "Разрешить / Отмена" dialog first. */
enum class ActionRisk { LOW, CONFIRM }

/** The complete list of device actions the assistant may request. Anything else is refused. */
sealed class DeviceAction(val id: String, val risk: ActionRisk) {
    data class OpenApp(val appName: String) : DeviceAction("open_app", ActionRisk.LOW)
    object PlaySavedMusic : DeviceAction("play_saved_music", ActionRisk.LOW)
    object OpenVpnSettings : DeviceAction("open_vpn_settings", ActionRisk.CONFIRM)
    data class LatestVideo(val channelHandle: String) : DeviceAction("latest_video", ActionRisk.LOW)
}

/**
 * Reads an action from the model's reply. The model is asked (see AiOrchestrator prompt) to put one line
 * of the form `ACTION: <id> [argument]`. Unknown ids and missing arguments return null.
 */
object DeviceActionParser {
    private val LINE = Regex("^ACTION:\\s*([a-z_]+)(?:[ \\t]+(.+))?$", RegexOption.MULTILINE)

    fun parse(reply: String): DeviceAction? {
        val m = LINE.find(reply) ?: return null
        val id = m.groupValues[1]
        val arg = m.groupValues[2].trim()
        return when (id) {
            "open_app" -> if (arg.isNotEmpty()) DeviceAction.OpenApp(arg) else null
            "play_saved_music" -> DeviceAction.PlaySavedMusic
            "open_vpn_settings" -> DeviceAction.OpenVpnSettings
            "latest_video" -> if (arg.isNotEmpty()) DeviceAction.LatestVideo(arg) else null
            else -> null
        }
    }

    /** Text shown in the confirmation dialog, so the user knows exactly what will happen. */
    fun describe(action: DeviceAction): String = when (action) {
        is DeviceAction.OpenApp -> "Открыть приложение «${action.appName}»?"
        DeviceAction.PlaySavedMusic -> "Включить сохранённую музыку?"
        DeviceAction.OpenVpnSettings -> "Открыть настройки VPN? Включать или выключать будете сами."
        is DeviceAction.LatestVideo -> "Открыть последнее видео канала @${action.channelHandle}?"
    }
}
