package com.wesh.app

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.RemoteViews
import com.wesh.app.nexus.PulseModel

/**
 * WESH Pulse (WESH NEXT Block F): WESH inside Android itself. A Quick Settings tile that pauses or
 * resumes Always On, a home screen widget with states and counts only, and launcher shortcuts.
 * None of them shows a contact's name or a message, because all three can be seen while locked.
 */
internal object WeshPulse {
    const val EXTRA_OPEN = "com.wesh.app.OPEN"
    val TARGETS = setOf("safe", "chats", "radar")

    /** Reads the current state. Touches the database, so call it off the main thread. */
    fun status(context: Context): PulseModel.Status {
        val settings = WeshContinuousService.alwaysOnSettings(context)
        val (reachable, pending) = runCatching {
            ChatStore(context.applicationContext).use { store ->
                val trusted = store.contacts().filterNot { it.blocked }
                val reachable = com.wesh.app.nexus.AlwaysOnConsent.reachable(settings.enabled,
                    trusted.map { it.fingerprint }, settings.excluded).size
                reachable to trusted.sumOf { runCatching { store.pending(it.fingerprint).size }.getOrDefault(0) }
            }
        }.getOrDefault(0 to 0)
        return PulseModel.Status(settings.enabled, settings.decided, WeshContinuousService.alwaysOnRunning, reachable, pending)
    }

    /** Asks the tile and every widget to redraw. Cheap; safe to call whenever Always On changes. */
    fun refresh(context: Context) {
        val app = context.applicationContext
        runCatching { TileService.requestListeningState(app, ComponentName(app, WeshTileService::class.java)) }
        val manager = AppWidgetManager.getInstance(app) ?: return
        val ids = runCatching { manager.getAppWidgetIds(ComponentName(app, WeshStatusWidget::class.java)) }.getOrNull()
        if (ids == null || ids.isEmpty()) return
        Thread { runCatching { WeshStatusWidget.draw(app, manager, ids, status(app)) } }.start()
    }

    fun openIntent(context: Context, target: String): PendingIntent = PendingIntent.getActivity(context, target.hashCode(),
        Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN, target)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** Long-press shortcuts on the launcher icon. Dynamic, so they follow the installed package name. */
    fun publishShortcuts(context: Context) {
        if (Build.VERSION.SDK_INT < 25) return
        val manager = context.getSystemService(ShortcutManager::class.java) ?: return
        val icon = Icon.createWithResource(context, R.drawable.ic_wesh_tile)
        fun shortcut(id: String, label: String, longLabel: String) = ShortcutInfo.Builder(context, id)
            .setShortLabel(label).setLongLabel(longLabel).setIcon(icon)
            .setIntent(Intent(context, MainActivity::class.java).setAction(Intent.ACTION_VIEW).putExtra(EXTRA_OPEN, id)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            .build()
        runCatching {
            manager.dynamicShortcuts = listOf(
                shortcut("safe", "WESH Safe", "Pedir ayuda o avisar que estás bien"),
                shortcut("chats", "Chats", "Abrir tus conversaciones"),
                shortcut("radar", "Radar", "Buscar personas cerca")
            )
        }
    }
}

/** Quick Settings tile: pauses or resumes Always On. It never gives the first consent itself. */
class WeshTileService : TileService() {
    override fun onStartListening() {
        val tile = qsTile ?: return
        Thread {
            val view = PulseModel.view(WeshPulse.status(applicationContext))
            mainExecutor.execute {
                tile.label = getString(R.string.wesh_tile_label)
                tile.state = when (view.tile) {
                    PulseModel.Tile.ACTIVE -> Tile.STATE_ACTIVE
                    PulseModel.Tile.INACTIVE -> Tile.STATE_INACTIVE
                    PulseModel.Tile.UNAVAILABLE -> Tile.STATE_UNAVAILABLE
                }
                if (Build.VERSION.SDK_INT >= 29) tile.subtitle = view.tileSubtitle
                tile.contentDescription = "${view.title}. ${view.detail}"
                tile.updateTile()
            }
        }.start()
    }

    override fun onClick() {
        Thread {
            val status = WeshPulse.status(applicationContext)
            when (PulseModel.tap(status)) {
                PulseModel.Tap.PAUSE -> WeshContinuousService.pauseAlwaysOn(applicationContext)
                PulseModel.Tap.RESUME -> {
                    // Android may refuse to start a foreground service from here. The choice is kept
                    // either way, and WESH starts the service the next time it opens.
                    val started = runCatching { WeshContinuousService.setAlwaysOnEnabled(applicationContext, true) }.isSuccess
                    if (!started) mainExecutor.execute { openApp("radar") }
                }
                PulseModel.Tap.OPEN_APP -> mainExecutor.execute { openApp("radar") }
            }
            WeshPulse.refresh(applicationContext)
            mainExecutor.execute { onStartListening() }
        }.start()
    }

    @Suppress("DEPRECATION")
    private fun openApp(target: String) {
        if (Build.VERSION.SDK_INT >= 34) startActivityAndCollapse(WeshPulse.openIntent(this, target))
        else startActivityAndCollapse(Intent(this, MainActivity::class.java).putExtra(WeshPulse.EXTRA_OPEN, target)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
    }
}

/** Home screen widget: Always On state and how many messages wait, with Open and WESH Safe. */
class WeshStatusWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        val pending = goAsync()
        Thread {
            try { draw(context.applicationContext, manager, ids, WeshPulse.status(context.applicationContext)) }
            catch (_: Exception) { /* The widget keeps its last state. */ }
            finally { pending.finish() }
        }.start()
    }

    companion object {
        fun draw(context: Context, manager: AppWidgetManager, ids: IntArray, status: PulseModel.Status) {
            val view = PulseModel.view(status)
            val views = RemoteViews(context.packageName, R.layout.wesh_widget).apply {
                setTextViewText(R.id.wesh_widget_status, view.title)
                setTextViewText(R.id.wesh_widget_detail, view.detail)
                setOnClickPendingIntent(R.id.wesh_widget_root, WeshPulse.openIntent(context, "chats"))
                setOnClickPendingIntent(R.id.wesh_widget_open, WeshPulse.openIntent(context, "chats"))
                setOnClickPendingIntent(R.id.wesh_widget_safe, WeshPulse.openIntent(context, "safe"))
            }
            manager.updateAppWidget(ids, views)
        }
    }
}
