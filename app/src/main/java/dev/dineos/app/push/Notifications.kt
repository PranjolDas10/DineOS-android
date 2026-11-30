package dev.dineos.app.push

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import dev.dineos.app.MainActivity
import dev.dineos.app.R

/** One notification channel per alert kind, so the owner can silence "price changed" without
 * losing "closing checklist overdue". The ids are the backend's alert kinds: FCM puts a message
 * on the channel named in its `android.notification.channel_id`. */
enum class AlertChannel(val id: String, @param:StringRes val label: Int, val importance: Int) {
    ChecklistOverdue("checklist_overdue", R.string.channel_checklist_overdue, NotificationManager.IMPORTANCE_HIGH),
    LowStock("low_stock", R.string.channel_low_stock, NotificationManager.IMPORTANCE_HIGH),
    PriceChange("price_change", R.string.channel_price_change, NotificationManager.IMPORTANCE_DEFAULT),

    // Any kind added to the backend later lands here until the app learns its own channel.
    // Named in the manifest as FCM's default channel.
    Other("alerts", R.string.channel_alerts, NotificationManager.IMPORTANCE_DEFAULT);

    companion object {
        fun forKind(kind: String?) = entries.firstOrNull { it.id == kind } ?: Other
    }
}

object Notifications {
    const val EXTRA_TARGET = "target"
    const val EXTRA_ALERT_ID = "alert_id"

    /** Safe to call on every start: creating a channel that exists changes nothing. */
    fun createChannels(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java)
        for (channel in AlertChannel.entries) manager.createNotificationChannel(NotificationChannel(channel.id, context.getString(channel.label), channel.importance))
    }

    /** Whether a notification would actually show: false before Android 13's permission is
     * granted (and if the owner turned them off in settings). */
    fun allowed(context: Context): Boolean =
        (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU || ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) &&
            context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun prefs(context: Context) = context.getSharedPreferences("push", Context.MODE_PRIVATE)

    /** True once the owner answered the in-app prompt (either way), so it is never asked twice.
     * Android itself stops showing its dialog after two refusals, so asking again would do nothing. */
    fun asked(context: Context) = prefs(context).getBoolean("asked", false)

    fun markAsked(context: Context) = prefs(context).edit().putBoolean("asked", true).apply()

    /** Whether to offer to turn alerts on: Android 13+ only (older versions need no permission),
     * not already allowed, not answered before. */
    fun shouldAsk(context: Context) = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !allowed(context) && !asked(context)

    /** The tap: opens the app with the alert's target in the intent, which MainActivity routes. */
    fun open(context: Context, target: String?, alertId: String?): PendingIntent {
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra(EXTRA_TARGET, target)
            .putExtra(EXTRA_ALERT_ID, alertId)
        // One PendingIntent per alert: they differ only in their extras, which the system
        // ignores when matching, so the request code keeps each one's own target.
        return PendingIntent.getActivity(context, alertId.hashCode(), intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** For a message that arrives while the app is open: the system only draws FCM's own
     * notification when the app is in the background, so the app draws this one. The tag is the
     * alert id, the same one FCM uses, so a repeat replaces instead of stacking. */
    fun show(context: Context, kind: String?, title: String, body: String, target: String?, alertId: String?) {
        if (!allowed(context)) return
        val notification = NotificationCompat.Builder(context, AlertChannel.forKind(kind).id)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(open(context, target, alertId))
            .setAutoCancel(true)
            .build()
        context.getSystemService(NotificationManager::class.java).notify(alertId, 0, notification)
    }
}
