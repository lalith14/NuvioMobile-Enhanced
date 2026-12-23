package com.nuvio.app.features.details

import kotlinx.atomicfu.locks.SynchronizedObject
import kotlinx.atomicfu.locks.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * Fork (24 Dec): several parts of the app often ask for the same thing at the same moment (Home asked for one film
 * four times at the start): while a request runs, everybody who asks for the same [key] waits for that one.
 * The request belongs to [scope], so somebody who stops waiting doesn't stop it for the others.
 */
internal class ForkSharedRequests<T>(private val scope: CoroutineScope) {
    private val lock = SynchronizedObject()
    private val running = HashMap<String, Deferred<T>>()

    /** [onShared] is called when a running request is used instead of a new one. */
    suspend fun get(key: String, onShared: () -> Unit = {}, load: suspend () -> T): T {
        var shared = true
        val request = synchronized(lock) {
            running[key]?.takeIf { it.isActive } ?: scope.async { load() }.also { started ->
                shared = false
                running[key] = started
                started.invokeOnCompletion {
                    synchronized(lock) { if (running[key] === started) running.remove(key) }
                }
            }
        }
        if (shared) onShared()
        return request.await()
    }
}
