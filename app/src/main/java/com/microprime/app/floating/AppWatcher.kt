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
 *
 * ## Как это работает
 *
 * Система шлёт события `ACTIVITY_RESUMED` (activity вышла на экран) и
 * `ACTIVITY_PAUSED` / `ACTIVITY_STOPPED` (activity ушла в фон). Чтобы найти
 * текущее приложение, нужно пройти события **с конца**, поддерживая стек
 * «живых» пакетов:
 *
 *  * `PAUSED/STOPPED` — пакет ушёл в фон, убираем его из стека;
 *  * `RESUMED` — пакет вышел на экран. Если он уже есть в стеке, значит
 *    мы вернулись в то же приложение (например, открыли диалог) — это оно.
 *
 * Если шаг «пакет уже в стеке» не сработал, берём самого верхнего из стека.
 */
class AppWatcher(
    private val context: Context,
    private val onChanged: (String?) -> Unit
) {
    private val handler = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)

    @Volatile
    private var lastPackage: String? = null

    /** Пакет MicroPrime — его игнорируем, чтобы окно не прятало само себя. */
    private val ownPackage: String = context.packageName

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

    /**
     * Возвращает packageName текущего foreground-приложения.
     *
     * Если определить не удалось — возвращает последнее известное значение
     * (окно не должно дёргаться туда-сюда из-за одного сбоя опроса).
     */
    private fun queryForegroundPackage(): String? {
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return lastPackage

        val now = System.currentTimeMillis()
        val begin = now - QUERY_WINDOW_MS

        val events = try {
            usm.queryEvents(begin, now)
        } catch (t: Throwable) {
            return lastPackage
        }

        // Собираем события и сортируем по времени.
        val list = ArrayList<Event>(32)
        val event = UsageEvents.Event()
        try {
            while (events.hasNextEvent()) {
                events.getNextEvent(event)
                val pkg = event.packageName ?: continue
                if (pkg == ownPackage) continue
                list.add(Event(event.timeStamp, event.eventType, pkg))
            }
        } catch (t: Throwable) {
            return lastPackage
        }

        if (list.isEmpty()) return lastPackage

        list.sortBy { it.time }

        // Проходим с конца, поддерживая стек живых пакетов.
        val live = ArrayList<String>(4)
        var found: String? = null

        for (i in list.indices.reversed()) {
            val e = list[i]
            when (e.type) {
                UsageEvents.Event.ACTIVITY_RESUMED -> {
                    if (live.contains(e.pkg)) {
                        // Вернулись в уже «живое» приложение — оно и есть текущее.
                        found = e.pkg
                        break
                    }
                    live.add(e.pkg)
                }
                UsageEvents.Event.ACTIVITY_PAUSED,
                UsageEvents.Event.ACTIVITY_STOPPED -> {
                    live.remove(e.pkg)
                }
            }
        }

        // Не нашли однозначного кандидата — берём верхушку стека.
        if (found == null && live.isNotEmpty()) {
            found = live.last()
        }

        return found ?: lastPackage
    }

    /** Событие использования. */
    private data class Event(
        val time: Long,
        val type: Int,
        val pkg: String,
    )

    companion object {
        private const val POLL_INTERVAL_MS = 600L

        /** Окно опроса событий: 5 секунд достаточно. */
        private const val QUERY_WINDOW_MS = 5_000L
    }
}
