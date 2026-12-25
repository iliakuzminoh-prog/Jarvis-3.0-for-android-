package com.urchi.jarvis.actions

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import com.urchi.jarvis.YoutubeLatestVideo

/**
 * Runs a [DeviceAction] that was already parsed and whitelisted by [DeviceActionParser].
 * CONFIRM actions wait for the user's explicit "Разрешить" before anything runs.
 */
class DeviceActionRunner(
    private val activity: Activity,
    private val playSavedMusic: () -> Result<String>
) {
    private val main = Handler(Looper.getMainLooper())

    fun execute(action: DeviceAction, onResult: (String) -> Unit) {
        if (action.risk == ActionRisk.CONFIRM) {
            AlertDialog.Builder(activity)
                .setTitle("Подтверждение")
                .setMessage(DeviceActionParser.describe(action))
                .setPositiveButton("Разрешить") { _, _ -> run(action, onResult) }
                .setNegativeButton("Отмена") { _, _ -> onResult("Отменено") }
                .setCancelable(false)
                .show()
        } else {
            run(action, onResult)
        }
    }

    private fun run(action: DeviceAction, onResult: (String) -> Unit) {
        when (action) {
            is DeviceAction.OpenApp -> onResult(openApp(action.appName))
            DeviceAction.PlaySavedMusic -> onResult(
                playSavedMusic().fold(
                    onSuccess = { "Включил: $it" },
                    onFailure = { "Не получилось включить музыку: ${it.message}" }
                )
            )
            DeviceAction.OpenVpnSettings -> onResult(openVpnSettings())
            is DeviceAction.LatestVideo -> Thread {
                val msg = YoutubeLatestVideo.fetchLatestByHandle(action.channelHandle).fold(
                    onSuccess = { (videoId, title) ->
                        main.post {
                            activity.startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse(YoutubeLatestVideo.watchUrl(videoId)))
                            )
                        }
                        "Открываю последнее видео: $title"
                    },
                    onFailure = { "Не нашёл последнее видео канала: ${it.message}" }
                )
                main.post { onResult(msg) }
            }.start()
        }
    }

    /** Finds an installed launcher app whose label contains the requested name (case-insensitive). */
    private fun openApp(name: String): String {
        val pm = activity.packageManager
        val wanted = name.lowercase()
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val match = pm.queryIntentActivities(launcher, PackageManager.MATCH_ALL)
            .firstOrNull { info ->
                info.loadLabel(pm).toString().lowercase().contains(wanted)
            }
            ?: return "Не нашёл приложение «$name»"
        val intent = pm.getLaunchIntentForPackage(match.activityInfo.packageName)
            ?: return "Приложение «$name» нельзя открыть"
        activity.startActivity(intent)
        return "Открыл ${match.loadLabel(pm)}"
    }

    private fun openVpnSettings(): String {
        return try {
            activity.startActivity(Intent("android.settings.VPN_SETTINGS"))
            "Открыл настройки VPN"
        } catch (_: Exception) {
            activity.startActivity(Intent(Settings.ACTION_SETTINGS))
            "Открыл системные настройки (раздел VPN не найден на этом устройстве)"
        }
    }
}
