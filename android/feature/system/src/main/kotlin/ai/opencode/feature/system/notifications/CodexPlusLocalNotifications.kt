package ai.opencode.feature.system.notifications

import ai.opencode.core.dependencies.AppContext
import ai.opencode.core.dependencies.dependency
import ai.opencode.core.sharing.SharedKeys
import ai.opencode.core.sharing.shared
import ai.opencode.feature.system.NotificationDestination
import ai.opencode.feature.system.R
import ai.opencode.server.OpenCodeClient
import ai.opencode.server.OpenCodeServer
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.net.Uri
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.CancellationException

/** Local alerts only while an authenticated event stream is running; no background wakeup. */
internal object CodexPlusLocalNotifications {
    internal suspend fun authorized(enabled: Boolean, check: suspend () -> Unit): Boolean {
        if (!enabled) return false
        return try {
            check()
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    suspend fun post(server: OpenCodeServer, sessionID: String, approval: Boolean) {
        val notifications = SessionNotifications.shared
        val destination = NotificationDestination(server.persistenceID, sessionID)
        val enabled = server.isCodexPlus && destination.isValid && notifications.setting(server).isOn &&
            notifications.permissionStatus() == NotificationPermission.Enabled && !notifications.isOnScreen(sessionID) &&
            "${server.persistenceID}|$sessionID" !in shared(SharedKeys.mutedSessionKeys).value &&
            (approval || notifications.setting(server).level != PushLevel.Attention)
        if (!authorized(enabled) { dependency(OpenCodeClient).health(server) }) return
        if (!notifications.setting(server).isOn || notifications.permissionStatus() != NotificationPermission.Enabled) return
        val context = dependency(AppContext)
        val intent = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        intent.action = NotificationDestination.ACTION_OPEN
        intent.data = Uri.Builder().scheme("opencode-local-notification").authority("thread")
            .appendPath(server.persistenceID).appendPath(sessionID).appendPath(if (approval) "approval" else "finished").build()
        intent.putExtra(NotificationDestination.EXTRA_SERVER, server.persistenceID)
        intent.putExtra(NotificationDestination.EXTRA_SESSION, sessionID)
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val open = PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        SystemNotificationChannels.ensure(context)
        val channel = if (approval) SystemNotificationChannels.PUSH_ATTENTION else SystemNotificationChannels.PUSH_FINISHED
        val notification = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_opencode_mark)
            .setContentTitle(NotificationContent.PLACEHOLDER_TITLE)
            .setContentText(context.getString(if (approval) R.string.system_push_public_permission else R.string.system_push_finished))
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setContentIntent(open)
            .build()
        runCatching { NotificationManagerCompat.from(context).notify(intent.data.toString(), 4203, notification) }
    }
}
