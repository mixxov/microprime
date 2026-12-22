package com.microprime.app.floating

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Отслеживает, какое приложение сейчас на переднем плане.
 *
 * Использует [UsageStatsManager] — это единственный штатный способ узнать
 * текущее foreground-приложение (нужно разрешение «Данные об использовании»).
 */
class AppWatcher(
    private val context: Context,
    private val onChanged: (String?) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)

    @Volatile
    private var lastPackage: String? = null

    private val pollTask = object : Runnable {
        override fun run() {
            if (!running.get()) return
            val current = queryForegroundPackage()
            if (current != lastPackage) {
                lastPackage = current
                onChanged(current)
            }
            handler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        handler.post(pollTask)
    }

    fun stop() {
        running.set(false)
        handler.removeCallbacks(pollTask)
    }

    /** Возвращает packageName текущего foreground-приложения. */
    private fun queryForegroundPackage(): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null

        val now = System.currentTimeMillis()
        val begin = now - 5_000

        val events = try {
            usm.queryEvents(begin, now)
        } catch (t: Throwable) {
            return null
        }

        var latest: String? = null
        var latestAt = 0L

        val event = UsageEvents.Event()
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            when (event.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (event.timeStamp >= latestAt) {
                        latestAt = event.timeStamp
                        latest = event.packageName
                    }
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    // Если наш пакет ушёл в фон — текущим считаем следующий.
                    if (event.packageName == latest && event.timeStamp >= latestAt) {
                        latest = null
                        latestAt = event.timeStamp
                    }
                }
            }
        }

        return latest
    }

    companion object {
        private const val POLL_INTERVAL_MS = 700L
    }
}
