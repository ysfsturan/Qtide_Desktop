package com.qtide.core.server

import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CancellationException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deduplicates in-flight download/decrypt work per cache key. Two callers asking for
 * the same key share one job and wait on its latch; failures release waiters and let
 * the next caller start a fresh job.
 *
 * Hardening (plan 04 §7.1):
 *  - a transient [IOException] is retried [retries] times (default once), other failures are not;
 *  - a job that exceeds [jobTimeoutMs] is failed with [TimeoutException], removed from the
 *    map and its worker thread is interrupted;
 *  - shutdown fails every pending job with [CancellationException] and interrupts workers
 *    (downloaders delete their `.part` file on interrupt).
 */
class DownloadJobs(
    threads: Int = DEFAULT_THREADS,
    queueCapacity: Int = DEFAULT_QUEUE,
    private val retries: Int = DEFAULT_RETRIES,
    private val jobTimeoutMs: Long = DEFAULT_JOB_TIMEOUT_MS,
) {
    enum class State { RUNNING, DONE, FAILED }

    class Job internal constructor(val key: String) {
        @Volatile
        var state: State = State.RUNNING
            private set

        @Volatile
        var error: Throwable? = null
            private set

        /** 1-based number of the attempt currently running (or the last one run). */
        @Volatile
        var attempt: Int = 1
            internal set

        @Volatile
        internal var worker: Thread? = null

        @Volatile
        internal var timeout: ScheduledFuture<*>? = null

        private val finished = AtomicBoolean(false)
        private val latch = CountDownLatch(1)

        val isDone: Boolean get() = latch.count == 0L

        /** Waits up to [timeoutMs]; true when the job finished (successfully or not). */
        fun await(timeoutMs: Long): Boolean = latch.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** Waits until the job finishes. */
        fun await() = latch.await()

        /** First terminal transition wins; later completions (e.g. after a timeout) are ignored. */
        internal fun complete(state: State, error: Throwable?) {
            if (!finished.compareAndSet(false, true)) return
            this.state = state
            this.error = error
            timeout?.cancel(false)
            latch.countDown()
        }
    }

    sealed interface EnsureOutcome {
        val job: Job?

        data class Started(override val job: Job) : EnsureOutcome
        data class Joined(override val job: Job) : EnsureOutcome
        data object Busy : EnsureOutcome {
            override val job: Job? = null
        }
    }

    private val jobs = ConcurrentHashMap<String, Job>()
    private val executor = ThreadPoolExecutor(
        threads,
        threads,
        60L,
        TimeUnit.SECONDS,
        ArrayBlockingQueue(queueCapacity),
        threadFactory("qtide-download"),
        ThreadPoolExecutor.AbortPolicy(),
    )
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor(
        threadFactory("qtide-download-timeout"),
    )

    fun ensure(key: String, work: () -> Unit): EnsureOutcome {
        while (true) {
            val existing = jobs[key]
            if (existing != null) return EnsureOutcome.Joined(existing)
            val job = Job(key)
            if (jobs.putIfAbsent(key, job) != null) continue
            return try {
                executor.execute { runJob(job, work) }
                if (jobTimeoutMs > 0) {
                    job.timeout = scheduler.schedule({ onTimeout(job) }, jobTimeoutMs, TimeUnit.MILLISECONDS)
                    if (job.isDone) job.timeout?.cancel(false)
                }
                EnsureOutcome.Started(job)
            } catch (e: RejectedExecutionException) {
                jobs.remove(key, job)
                job.complete(State.FAILED, e)
                EnsureOutcome.Busy
            }
        }
    }

    private fun onTimeout(job: Job) {
        if (job.state != State.RUNNING || job.isDone) return
        jobs.remove(job.key, job)
        job.complete(State.FAILED, TimeoutException("download timed out after ${jobTimeoutMs} ms"))
        job.worker?.interrupt()
    }

    private fun runJob(job: Job, work: () -> Unit) {
        job.worker = Thread.currentThread()
        var error: Throwable? = null
        var attempt = 1
        try {
            while (true) {
                job.attempt = attempt
                try {
                    work()
                    error = null
                    break
                } catch (t: Throwable) {
                    error = t
                    val retryable = t is IOException &&
                        t !is InterruptedIOException &&
                        attempt <= retries &&
                        job.state == State.RUNNING &&
                        !Thread.currentThread().isInterrupted
                    if (!retryable) break
                    attempt++
                }
            }
        } finally {
            job.worker = null
        }
        jobs.remove(job.key, job)
        job.complete(if (error == null) State.DONE else State.FAILED, error)
    }

    /** Cancels queued/running work; every pending waiter is released with a failure. */
    fun shutdownNow() {
        val pending = jobs.values.toList()
        jobs.clear()
        for (job in pending) {
            job.complete(State.FAILED, CancellationException("shutdown"))
        }
        scheduler.shutdownNow()
        executor.shutdownNow()
    }

    fun activeCount(): Int = executor.activeCount

    /** True while any download/decrypt job is queued or running (idle auto-stop keeps the server alive). */
    fun hasActiveJobs(): Boolean = jobs.isNotEmpty() || executor.activeCount > 0

    fun queueSize(): Int = executor.queue.size

    fun isShutdown(): Boolean = executor.isShutdown

    fun awaitTermination(timeoutMs: Long): Boolean = executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)

    private fun threadFactory(prefix: String): ThreadFactory {
        val counter = AtomicInteger(1)
        return ThreadFactory { r ->
            Thread(r, "$prefix-${counter.getAndIncrement()}").apply { isDaemon = true }
        }
    }

    companion object {
        const val DEFAULT_THREADS: Int = 2
        const val DEFAULT_QUEUE: Int = 32
        const val DEFAULT_RETRIES: Int = 1
        const val DEFAULT_JOB_TIMEOUT_MS: Long = 600_000L
    }
}
