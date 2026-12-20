package com.lttbdd.socialagent.data.comments

import android.Manifest
import com.lttbdd.socialagent.data.demo.DemoModeStore
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.lttbdd.socialagent.MainActivity
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.model.Comment
import kotlinx.coroutines.flow.first
import javax.inject.Inject
import dagger.hilt.android.qualifiers.ApplicationContext

class CommentNotificationPublisher @Inject constructor(
    @ApplicationContext
    private val context: Context,
    private val demoMode: DemoModeStore,
    private val preferences: CommentNotificationPreferences,
) {
    suspend fun publish(comments: List<Comment>): Set<Pair<com.lttbdd.socialagent.core.model.ChannelType, String>> {
        if (comments.isEmpty() || demoMode.isEnabled() || !NotificationManagerCompat.from(context).areNotificationsEnabled() ||
            (android.os.Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
        ) return emptySet()
        val settings = preferences.settings.first()
        return comments.filter { settings.enabled(it.channel) }.mapNotNull { comment ->
            if (publishOne(comment)) comment.channel to comment.id else null
        }.toSet()
    }

    private fun publishOne(comment: Comment): Boolean {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) != PackageManager.PERMISSION_GRANTED
        ) return false
        val intent = Intent(context, MainActivity::class.java).apply {
            action = ACTION_OPEN_COMMENT
            putExtra(EXTRA_COMMENT_ID, comment.id)
            putExtra(EXTRA_CHANNEL, comment.channel.name)
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            (comment.channel.name + comment.id).hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val publicVersion = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_comments)
            .setContentTitle(context.getString(R.string.comment_notification_public_title))
            .setContentText(context.getString(R.string.comment_notification_public_text))
            .build()
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_nav_comments)
            .setContentTitle(context.getString(R.string.comment_notification_title))
            .setContentText(context.getString(R.string.comment_notification_text))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .build()
        try {
            NotificationManagerCompat.from(context).notify((comment.channel.name + comment.id).hashCode(), notification)
            return true
        } catch (_: SecurityException) {
            // Quyền có thể bị thu hồi ngay sau khi kiểm tra.
            return false
        }
    }

    companion object {
        const val ACTION_OPEN_COMMENT = "com.lttbdd.socialagent.action.OPEN_COMMENT"
        const val EXTRA_COMMENT_ID = "commentId"
        const val EXTRA_CHANNEL = "channel"
        const val CHANNEL_ID = "new_comments"

        fun createChannel(context: Context) {
            if (android.os.Build.VERSION.SDK_INT < 26) return
            val channel = NotificationChannel(
                CHANNEL_ID,
                context.getString(R.string.comment_notification_channel_name),
                NotificationManager.IMPORTANCE_DEFAULT,
            ).apply { lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE }
            context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }
}
