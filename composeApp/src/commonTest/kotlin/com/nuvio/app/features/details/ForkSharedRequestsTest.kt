package com.nuvio.app.features.details

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Fork (24 Dec): the same details asked for several times at once are downloaded once. */
class ForkSharedRequestsTest {
    private fun requests() = ForkSharedRequests<Int>(CoroutineScope(SupervisorJob() + Dispatchers.Default))

    @Test
    fun fourAtOnceIsOneDownload() = runBlocking {
        val shared = requests()
        val gate = CompletableDeferred<Unit>()
        var loads = 0
        var waited = 0
        val answers = List(4) {
            async(start = CoroutineStart.UNDISPATCHED) {
                shared.get("movie:tt1", onShared = { waited++ }) { loads++; gate.await(); 7 }
            }
        }
        gate.complete(Unit)
        assertEquals(listOf(7, 7, 7, 7), answers.awaitAll())
        assertEquals(1, loads)
        assertEquals(3, waited)
    }

    @Test
    fun afterwardsItIsAskedAgain() = runBlocking {
        val shared = requests()
        var loads = 0
        assertEquals(1, shared.get("a") { ++loads })
        assertEquals(2, shared.get("a") { ++loads })
    }

    @Test
    fun aFailureIsNotKept() = runBlocking {
        val shared = requests()
        assertTrue(runCatching { shared.get("a") { error("no internet") } }.isFailure)
        assertEquals(5, shared.get("a") { 5 })
    }

    @Test
    fun whoStopsWaitingDoesNotStopItForTheOthers() = runBlocking {
        val shared = requests()
        val gate = CompletableDeferred<Unit>()
        val first = async(start = CoroutineStart.UNDISPATCHED) { shared.get("a") { gate.await(); 9 } }
        val second = async(start = CoroutineStart.UNDISPATCHED) { shared.get("a") { 0 } }
        first.cancelAndJoin()
        gate.complete(Unit)
        assertEquals(9, second.await())
    }
}
