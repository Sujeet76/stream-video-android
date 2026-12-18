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

    /** Registrations ended and not yet over, by their completion job. Guarded by [lock]. */
    private val ending = LinkedHashSet<Job>()

    /**
     * Tracks an ended registration until [done] completes, so a registration started meanwhile
     * waits for it in [awaitEnding].
     */
    fun trackEnding(done: Job) {
        synchronized(lock) {
            if (ending.size >= ENDING_COUNT_WARN) {
                // Each one ends within core-telecom's add-call timeout, or when Telecom answers
                // the disconnect: this many means Telecom stopped answering.
                logger.w { "[trackEnding] ${ending.size} registrations are still ending" }
            }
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
     * Past that the new registration goes ahead: it must not be lost to a slow Telecom. [except]
     * is the caller's own completion job, which is tracked when it is ended while it waits.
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

        /** Ending registrations past which something is wrong with Telecom. */
        const val ENDING_COUNT_WARN = 8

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
