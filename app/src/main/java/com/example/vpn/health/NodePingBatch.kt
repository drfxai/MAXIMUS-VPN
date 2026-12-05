package com.example.vpn.health

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore

/**
 * "Ping all": the per-node test ([com.example.vpn.ServerTester.ping], the same call the long-press "TCP ping" and
 * "Real delay" make) run for every node of the list, at most [PARALLEL] at a time. Each row updates as its own test
 * ends; nothing waits for a batch.
 */
object NodePingBatch {
    /** Nodes tested at the same time. */
    const val PARALLEL = 8

    /**
     * Runs [ping] for every item in list order, at most [parallel] at a time. [onStart] is called just before an
     * item's test and [onResult] as soon as it ends. A test that throws becomes [onError]'s result, so one bad node
     * never ends the run. Cancelling the caller stops new starts and returns once the running tests stop ([ping]
     * must be cancellable).
     */
    suspend fun <T, R> run(
        items: List<T>,
        parallel: Int = PARALLEL,
        ping: suspend (T) -> R,
        onError: (T, Throwable) -> R,
        onStart: suspend (T) -> Unit = {},
        onResult: suspend (T, R) -> Unit,
    ) = coroutineScope {
        val gate = Semaphore(parallel.coerceIn(1, 32))
        for (item in items) {
            gate.acquire()
            launch {
                try {
                    onStart(item)
                    val result = try {
                        ping(item)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        onError(item, e)
                    }
                    onResult(item, result)
                } finally {
                    gate.release()
                }
            }
        }
    }
}
