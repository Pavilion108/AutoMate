package com.automate.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import com.automate.R
import com.automate.geofence.GeofenceBroadcastReceiver

class AutoMateWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        for (appWidgetId in appWidgetIds) {
            updateAppWidget(context, appWidgetManager, appWidgetId)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            "com.automate.widget.ARM", "com.automate.widget.DISARM" -> {
                val broadcast = Intent(context, GeofenceBroadcastReceiver::class.java).apply {
                    action = when (intent.action) {
                        "com.automate.widget.ARM" -> "ARM_TODAY"
                        else -> "DISARM_TODAY"
                    }
                }
                context.sendBroadcast(broadcast)
                updateAllWidgets(context)
            }
            "com.automate.widget.REFRESH" -> {
                val broadcast = Intent(context, GeofenceBroadcastReceiver::class.java).apply {
                    action = "com.automate.REFRESH_LOCATION"
                }
                context.sendBroadcast(broadcast)
                updateAllWidgets(context)
            }
        }
    }

    private fun updateAllWidgets(context: Context) {
        val appWidgetManager = AppWidgetManager.getInstance(context)
        val appWidgetIds = appWidgetManager.getAppWidgetIds(
            ComponentName(context, AutoMateWidgetProvider::class.java)
        )
        for (id in appWidgetIds) {
            updateAppWidget(context, appWidgetManager, id)
        }
    }

    private fun updateAppWidget(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetId: Int
    ) {
        val views = RemoteViews(context.packageName, R.layout.widget_automate)

        views.setOnClickPendingIntent(
            R.id.widget_arm,
            getPendingIntent(context, "com.automate.widget.ARM", 101)
        )
        views.setOnClickPendingIntent(
            R.id.widget_disarm,
            getPendingIntent(context, "com.automate.widget.DISARM", 102)
        )
        views.setOnClickPendingIntent(
            R.id.widget_refresh,
            getPendingIntent(context, "com.automate.widget.REFRESH", 103)
        )

        appWidgetManager.updateAppWidget(appWidgetId, views)
    }

    private fun getPendingIntent(context: Context, action: String, requestCode: Int): PendingIntent {
        val intent = Intent(context, AutoMateWidgetProvider::class.java).apply {
            this.action = action
        }
        return PendingIntent.getBroadcast(
            context,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }
}
