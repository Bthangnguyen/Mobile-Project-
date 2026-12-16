package com.lttbdd.socialagent.feature.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.lttbdd.socialagent.MainActivity
import com.lttbdd.socialagent.R
import com.lttbdd.socialagent.core.database.dao.MetricsDao
import com.lttbdd.socialagent.core.database.dao.PostDao
import com.lttbdd.socialagent.core.model.ChannelType
import com.lttbdd.socialagent.core.model.PostStatus
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Widget màn hình chính hiển thị nhanh tổng follower và tương tác mới nhất từ Room (F7, Issue #69).
 */
class SocialGrowthWidgetProvider : AppWidgetProvider() {

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface WidgetEntryPoint {
        fun postDao(): PostDao
        fun metricsDao(): MetricsDao
    }

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        if (appWidgetIds.isEmpty()) return
        val pendingResult = goAsync()
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                val entryPoint = EntryPointAccessors.fromApplication(appContext, WidgetEntryPoint::class.java)
                val posts = entryPoint.postDao().getByStatus(listOf(PostStatus.PUBLISHED))
                val latestMetrics = entryPoint.metricsDao().observeLatestPerPost().first()
                val latestFollowers = ChannelType.entries.mapNotNull { channel ->
                    entryPoint.metricsDao().getLatestFollowers(channel)
                }
                val summary = SocialGrowthWidgetSummary.fromRoom(posts, latestMetrics, latestFollowers)
                appWidgetIds.forEach { widgetId ->
                    val views = buildRemoteViews(appContext, summary)
                    appWidgetManager.updateAppWidget(widgetId, views)
                }
            } catch (_: Exception) {
                appWidgetIds.forEach { widgetId ->
                    val views = buildRemoteViews(appContext, SocialGrowthWidgetSummary(null, 0L, 0, null))
                    appWidgetManager.updateAppWidget(widgetId, views)
                }
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        internal fun buildRemoteViews(
            context: Context,
            summary: SocialGrowthWidgetSummary,
        ): RemoteViews {
            val views = RemoteViews(context.packageName, R.layout.widget_social_growth)
            val locale = context.resources.configuration.locales[0]
            val intFormat = NumberFormat.getIntegerInstance(locale)
            val unavailable = context.getString(R.string.widget_value_unavailable)

            views.setTextViewText(
                R.id.tvWidgetFollowersValue,
                summary.totalFollowers?.let(intFormat::format) ?: unavailable,
            )
            views.setTextViewText(
                R.id.tvWidgetEngagementValue,
                if (summary.hasData) intFormat.format(summary.totalEngagement) else unavailable,
            )

            val updatedText = summary.lastUpdatedMillis?.let { ts ->
                val formatted = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT, locale)
                    .format(Date(ts))
                context.getString(R.string.widget_updated_format, formatted)
            } ?: context.getString(R.string.widget_empty_hint)
            views.setTextViewText(R.id.tvWidgetUpdated, updatedText)

            val launchIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                context,
                0,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            views.setOnClickPendingIntent(R.id.widgetRoot, pendingIntent)
            return views
        }
    }
}
