package com.nuvio.tv.core.runtime

import android.os.Process
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.asCoroutineDispatcher

/**
 * Thread pools whose priority is set against the render thread. A TV has four slow cores, and at
 * the default priority a row of posters being decoded holds all of them while frames wait.
 */
object UiSupportExecutors {
    // The lowest priority that stays in the foreground group. THREAD_PRIORITY_BACKGROUND would also
    // cap the CPU share, and posters would take too long to appear while the user keeps moving.
    private const val IMAGE_DECODE_PRIORITY = Process.THREAD_PRIORITY_BACKGROUND - 1

    /** Two cores stay free for the main and render threads. */
    val IMAGE_DECODE_THREADS = (Runtime.getRuntime().availableProcessors() - 2).coerceIn(2, 4)

    /** Decodes at full speed on idle cores and gives way as soon as a frame needs one. */
    val imageDecoding: CoroutineDispatcher by lazy {
        pool("ImageDecode", IMAGE_DECODE_THREADS, IMAGE_DECODE_PRIORITY)
            .asCoroutineDispatcher()
    }

    /** Warms the glyph cache for text that is about to be measured on the main thread. */
    val textMeasurement: Executor by lazy {
        pool("TextMeasure", threads = 1, priority = Process.THREAD_PRIORITY_DISPLAY)
    }

    private fun pool(name: String, threads: Int, priority: Int) = ThreadPoolExecutor(
        threads, threads, 30L, TimeUnit.SECONDS, LinkedBlockingQueue()
    ) { task ->
        Executors.defaultThreadFactory().newThread {
            Process.setThreadPriority(priority)
            task.run()
        }.apply {
            this.name = name
            isDaemon = true
        }
    }.apply { allowCoreThreadTimeOut(true) }
}
