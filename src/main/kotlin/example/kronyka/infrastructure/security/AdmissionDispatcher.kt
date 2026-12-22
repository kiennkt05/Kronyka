package example.kronyka.infrastructure.security

import io.micrometer.core.instrument.MeterRegistry
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** Each worker owns at most one Redis connection. Never delay a request to fill a pipeline. */
internal class AdmissionDispatcher(
    private val settings: AdmissionSettings,
    private val meters: MeterRegistry,
    private val execute: (List<Request>) -> List<Admission>
) : AutoCloseable {
    internal inner class Request(val budgets: List<Budget>) {
        val submitted = System.nanoTime()
        val result = CompletableFuture<Admission>()

        fun pending(): Boolean {
            if (System.nanoTime() - submitted >= timeout) fail(this, "deadline")
            return !result.isDone
        }
    }

    private val closed = AtomicBoolean()
    private val queue = ArrayBlockingQueue<Request>(settings.queueCapacity)
    private val timeout = TimeUnit.MILLISECONDS.toNanos(settings.decisionTimeoutMillis)
    private val waitTime = meters.timer("kronyka.admission.queue.wait")
    private val execution = meters.timer("kronyka.admission.pipeline.time")
    private val sizes = meters.summary("kronyka.admission.pipeline.size")
    private val workers = List(settings.connections) { index ->
        Thread.ofPlatform().daemon().name("admission-$index").start { runWorker() }
    }

    init {
        meters.gauge("kronyka.admission.queue.depth", queue) { it.size.toDouble() }
    }

    private fun fail(request: Request, reason: String): Admission {
        if (request.result.complete(Admission.Unavailable)) {
            meters.counter("kronyka.admission.failure", "reason", reason).increment()
        }
        return Admission.Unavailable
    }

    fun submit(budgets: List<Budget>): Admission {
        val request = Request(budgets)
        if (closed.get()) return fail(request, "closed")
        if (!queue.offer(request)) return fail(request, "queue_full")
        if (closed.get() && queue.remove(request)) return fail(request, "closed")
        return try {
            request.result.get(timeout - (System.nanoTime() - request.submitted), TimeUnit.NANOSECONDS)
        } catch (_: TimeoutException) {
            fail(request, "deadline")
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            fail(request, "interrupted")
        }
    }

    private fun runWorker() {
        while (!closed.get()) {
            val batch = ArrayList<Request>(settings.batchSize)
            try {
                batch.add(queue.take())
            } catch (_: InterruptedException) {
                return
            }
            queue.drainTo(batch, settings.batchSize - 1)
            val active = batch.filter { request ->
                val elapsed = System.nanoTime() - request.submitted
                waitTime.record(elapsed, TimeUnit.NANOSECONDS)
                request.pending()
            }
            if (active.isEmpty()) continue
            sizes.record(active.size.toDouble())
            val start = System.nanoTime()
            try {
                val results = execute(active)
                check(results.size == active.size)
                active.forEachIndexed { index, request -> request.result.complete(results[index]) }
            } catch (failure: RuntimeException) {
                // A partial write is ambiguous. Replaying a batch could debit a bucket twice.
                val reason = failureReason(failure)
                // Count transport failures once per pipeline, even after a caller's deadline.
                meters.counter("kronyka.admission.pipeline.failure", "reason", reason).increment()
                active.forEach { fail(it, reason) }
            } finally {
                execution.record(System.nanoTime() - start, TimeUnit.NANOSECONDS)
            }
        }
    }

    private fun failureReason(failure: RuntimeException): String {
        val chain = generateSequence<Throwable>(failure) { it.cause }
            .flatMap { sequenceOf(it) + it.suppressed.asSequence() }.toList()
        return when {
            chain.any { it is java.net.SocketTimeoutException } -> "socket_timeout"
            chain.any { it is java.net.SocketException || it is java.net.UnknownHostException } -> "connect"
            chain.any { it is java.util.NoSuchElementException } -> "borrow"
            chain.any { it is redis.clients.jedis.exceptions.JedisConnectionException } -> "connect"
            else -> "pipeline"
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        workers.forEach { it.interrupt() }
        while (true) fail(queue.poll() ?: break, "closed")
        workers.forEach { it.join() }
    }
}
