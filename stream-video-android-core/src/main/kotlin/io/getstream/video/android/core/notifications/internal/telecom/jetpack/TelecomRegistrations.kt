/*
 * Copyright (c) 2014-2026 Stream.io Inc. All rights reserved.
 *
 * Licensed under the Stream License;
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    https://github.com/GetStream/stream-video-android/blob/main/LICENSE
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.getstream.video.android.core.notifications.internal.telecom.jetpack

import io.getstream.log.taggedLogger
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Where every Telecom registration of the process runs, and the registrations that are ending.
 *
 * Why it exists (core-telecom 1.0.1; 1.1.0 has the same code): `CallsManager.addCall` leaks the
 * Telecom call when the coroutine that runs it is cancelled.
 * - Path A: cancelled while `addCall` waits for Telecom to create the connection. core-telecom
 *   removes its pending connection request only on a timeout, so Telecom still gets a Connection
 *   whose callbacks all run on the cancelled context: their `finally { setConnectionDisconnect }`
 *   never runs, and the call stays DIALING or RINGING, then DISCONNECTING, until the process dies.
 *   Every later call then shows "Placing this call will end your call" and fails.
 * - Path B: cancelled while registered, before the collector that carries out a Disconnect
 *   action has run. `addCall` throws without disconnecting the call.
 * Stream ran `addCall` in the call's scope, which its cleanup cancels right after a leave. So the
 * registration runs here instead, in a scope nothing cancels (core-telecom's add-call timeout
 * bounds the wait for the connection; [JetpackTelecomRepository.end] bounds the call), and is
 * disconnected through an ended signal rather than by cancellation.
 *
 * One per process, not per client: a sign-out cancels the client's scope and would hit the bug
 * again, and a redial on another client instance must still wait for the previous call.
 */
internal class TelecomRegistrations(
    /** Runs the registrations. Never cancelled. */
    val scope: CoroutineScope,
    /**
     * Runs the disconnect of an ended registration. The main thread in production: Telecom
     * creates the Connection on it, so a disconnect posted there lands after `createConnection`
     * has returned the Connection to Telecom, never on a Connection Telecom does not have yet.
     */
    val endDispatcher: CoroutineDispatcher,
) {
    private val logger by taggedLogger("TelecomRegistrations")
    private val lock = Any()

    /**
     * Registrations ended and not yet over, by their completion job. Guarded by [lock]. Bounded
     * in time: each leaves within core-telecom's 5 s add-call timeout, or once its disconnect is
     * answered or given up (JetpackTelecomRepository.DISCONNECT_TIMEOUT_MS_MAX).
     */
    private val ending = LinkedHashSet<Job>()

    /**
     * Registrations claimed and not yet ended nor over, by their owner's key, in the order they
     * started. Guarded by [lock]. Ended ones leave at once: they disconnect by themselves.
     */
    private val live = LinkedHashMap<Any, LiveRegistration>()

    private val _liveCids = MutableStateFlow<List<String>>(emptyList())

    /**
     * The cids of [live], each once. What the app's second line of defence compares with the
     * calls the client still knows: a cid here that the client has dropped was never left, and
     * its Telecom call would stay until the process dies.
     */
    val liveCids: StateFlow<List<String>> = _liveCids.asStateFlow()

    private class LiveRegistration(val cid: String, val end: () -> Unit)

    /**
     * A registration for [cid] started; [end] ends it as leaving the call does. Until
     * [untrackLive] with the same [key], [endLive] reaches it.
     */
    fun trackLive(key: Any, cid: String, end: () -> Unit) {
        synchronized(lock) {
            val previous = live.put(key, LiveRegistration(cid, end))
            check(previous == null) { "A registration is tracked twice" }
            publishLiveCids()
        }
    }

    /**
     * The registration under [key] ended or is over. Safe to call more than once: true only for
     * the call that took it out of the list.
     */
    fun untrackLive(key: Any): Boolean = synchronized(lock) {
        val removed = live.remove(key) != null
        if (removed) publishLiveCids()
        removed
    }

    /**
     * Ends every live registration for [cid], as leaving the call does: each disconnects its
     * Telecom call (at once, or as soon as Telecom creates it), bounded as a leave is. Returns
     * how many this call ended; 0 when none is live. A registration that ends or finishes by
     * itself meanwhile is neither ended again nor counted.
     */
    fun endLive(cid: String): Int {
        val matching = synchronized(lock) {
            live.entries.filter { it.value.cid == cid }.map { it.key to it.value.end }
        }
        // Outside the lock: ending takes the repository's lock, which is held around trackLive.
        // Each is taken out of the list first; one already gone ended or finished by itself.
        var endedCount = 0
        for ((key, end) in matching) {
            if (untrackLive(key)) {
                end()
                endedCount++
            }
        }
        check(endedCount <= matching.size) { "Ended more registrations than were live" }
        if (endedCount > 0) logger.w { "[endLive] ended $endedCount registration(s) of $cid" }
        return endedCount
    }

    private fun publishLiveCids() {
        check(Thread.holdsLock(lock)) { "Published outside the lock" }
        _liveCids.value = live.values.map { it.cid }.distinct()
    }

    /**
     * Tracks an ended registration until [done] completes, so a registration started meanwhile
     * waits for it in [awaitEnding].
     */
    fun trackEnding(done: Job) {
        synchronized(lock) {
            ending.add(done)
        }
        // Runs at once when it is already done, removing what was just added.
        done.invokeOnCompletion {
            synchronized(lock) { ending.remove(done) }
        }
    }

    /**
     * Waits, at most [ENDING_WAIT_MS_MAX], for the registrations that are ending to be over, so a
     * redial does not ask Telecom for a second connection while the first one is still pending.
     * Past that the new registration goes ahead: it must not be lost to a slow Telecom. Then two
     * connection requests can be pending at once, and core-telecom 1.0.1 may pair them with each
     * other's attributes; nothing leaks (each gets an owner, the ended one is disconnected).
     * [except] is the caller's own completion job, which is tracked when it is ended while it
     * waits.
     */
    suspend fun awaitEnding(except: Job) {
        val jobs = synchronized(lock) { ending.filter { it !== except } }
        if (jobs.isEmpty()) return
        logger.i { "[awaitEnding] waiting for ${jobs.size} ending registration(s)" }
        val result = withTimeoutOrNull(ENDING_WAIT_MS_MAX) { jobs.joinAll() }
        if (result == null) {
            logger.w { "[awaitEnding] still ending after ${ENDING_WAIT_MS_MAX} ms; going ahead" }
        }
    }

    internal companion object {
        /** How long a new registration waits for the ones that are ending. */
        const val ENDING_WAIT_MS_MAX = 1_000L

        /** The one instance of the process. */
        val process: TelecomRegistrations by lazy {
            TelecomRegistrations(
                scope = CoroutineScope(
                    SupervisorJob() + Dispatchers.Default + CoroutineName("TelecomRegistrations"),
                ),
                endDispatcher = Dispatchers.Main,
            )
        }
    }
}
