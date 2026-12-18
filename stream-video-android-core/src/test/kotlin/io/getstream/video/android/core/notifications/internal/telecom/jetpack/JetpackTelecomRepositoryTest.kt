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

import android.net.Uri
import android.os.Build
import android.os.ParcelUuid
import android.telecom.DisconnectCause
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import io.getstream.video.android.core.notifications.internal.telecom.IncomingCallTelecomAction
import io.getstream.video.android.model.StreamCallId
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class JetpackTelecomRepositoryTest {

    private val testDispatcher = StandardTestDispatcher()

    /** The parent of every registration's job: no child may be left once a call is over. */
    private val registrationsJob = SupervisorJob()
    private val registrations = TelecomRegistrations(
        scope = CoroutineScope(registrationsJob + testDispatcher),
        endDispatcher = testDispatcher,
    )
    private lateinit var callsManager: CallsManager
    private lateinit var incomingCallTelecomAction: IncomingCallTelecomAction
    private lateinit var repository: JetpackTelecomRepository

    @Before
    fun setup() {
        callsManager = mockk()
        incomingCallTelecomAction = mockk(relaxed = true)
        repository = newRepository()
    }

    private fun newRepository() = JetpackTelecomRepository(
        callsManager = callsManager,
        callId = StreamCallId("default", "call-id"),
        incomingCallTelecomAction = incomingCallTelecomAction,
        registrations = registrations,
    )

    @Test
    fun `registerCall invokes callback after Telecom enters call scope`() = runTest(
        testDispatcher,
    ) {
        val attributes = slot<CallAttributesCompat>()
        val callControlScope = mockk<CallControlScope>(relaxed = true) {
            every { coroutineContext } returns EmptyCoroutineContext
            every { getCallId() } returns ParcelUuid(UUID.randomUUID())
            every { currentCallEndpoint } returns emptyFlow()
            every { availableEndpoints } returns emptyFlow()
            every { isMuted } returns emptyFlow()
        }
        coEvery {
            callsManager.addCall(
                capture(attributes),
                any(),
                any(),
                any(),
                any(),
                any(),
            )
        } coAnswers {
            arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
        }
        var registeredStateSeen = false

        repository.registerCall(
            displayName = "Caller",
            address = Uri.parse("stream:call-id"),
            isIncoming = true,
            isVideoCall = true,
            onRegistered = {
                registeredStateSeen = repository.currentCall.value is TelecomCall.Registered
            },
            onException = { throw AssertionError("Unexpected registration failure", it) },
        )

        assertTrue(registeredStateSeen)
        assertEquals(CallAttributesCompat.DIRECTION_INCOMING, attributes.captured.direction)
        assertEquals(CallAttributesCompat.CALL_TYPE_VIDEO_CALL, attributes.captured.callType)
        assertTrue(repository.currentCall.value is TelecomCall.None)
    }

    @Test
    fun `registerCall buffers actions until collector starts`() = runTest(testDispatcher) {
        val callControlScope = mockk<CallControlScope>(relaxed = true) {
            every { coroutineContext } returns
                backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler)
            every { getCallId() } returns ParcelUuid(UUID.randomUUID())
            every { currentCallEndpoint } returns emptyFlow()
            every { availableEndpoints } returns emptyFlow()
            every { isMuted } returns emptyFlow()
        }
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } coAnswers {
            arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
        }
        val sendResults = mutableListOf<Boolean>()

        repository.registerCall(
            displayName = "Caller",
            address = Uri.parse("stream:call-id"),
            isIncoming = true,
            isVideoCall = false,
            onRegistered = {
                val registeredCall = repository.currentCall.value as TelecomCall.Registered
                sendResults += registeredCall.processAction(TelecomCallAction.ToggleMute(true))
                sendResults += registeredCall.processAction(TelecomCallAction.ToggleMute(false))
            },
            onException = { throw AssertionError("Unexpected registration failure", it) },
        )

        assertEquals(listOf(true, true), sendResults)
    }

    @Test
    fun `registerCall reports non-cancellation failures`() = runTest(testDispatcher) {
        val failure = IllegalStateException("Telecom rejected call")
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } throws failure
        val onException = mockk<(Exception) -> Unit>(relaxed = true)

        repository.registerCall(
            "Caller",
            Uri.parse("stream:call-id"),
            true,
            false,
            onRegistered = { error("Registration must not succeed") },
            onException = onException,
        )

        verify { onException(failure) }
        assertTrue(repository.currentCall.value is TelecomCall.None)
    }

    @Test
    fun `a registration retried from onException is not cleared by the failed one ending`() =
        runTest(testDispatcher) {
            // Goal: Android 17's fallback marks and starts a second registration from the first
            // one's onException; the first one ending must not reset the second one's state.
            // Method: fail once, mark the retry in onException, then run it as the launched
            // coroutine would, after the failed registerCall has returned.
            val callControlScope = registeredCallControlScope()
            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } throws IllegalStateException("Telecom rejected call") coAndThen {
                arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
            }
            assertFalse(repository.registering.value)
            repository.markRegistrationPending()

            repository.registerCall(
                "Caller",
                Uri.parse("stream:call-id"),
                true,
                false,
                onRegistered = { error("Registration must not succeed") },
                onException = {
                    // The failed call's state is already cleared when the retry starts.
                    assertTrue(repository.currentCall.value is TelecomCall.None)
                    repository.markRegistrationPending()
                },
            )

            // The first registration is over; the retry is still pending.
            assertTrue(repository.registering.value)
            assertTrue(repository.currentCall.value is TelecomCall.None)

            var registeredSeen = false
            repository.registerCall(
                "Caller",
                Uri.parse("stream:call-id"),
                true,
                false,
                onRegistered = {
                    registeredSeen = repository.currentCall.value is TelecomCall.Registered &&
                        repository.registering.value
                },
                onException = { throw AssertionError("Unexpected registration failure", it) },
            )

            assertTrue(registeredSeen)
            assertFalse(repository.registering.value)
        }

    @Test
    fun `a mark whose registration never runs is released`() = runTest(testDispatcher) {
        // Goal: a mark must not keep `registering` true when the call's scope ends before the
        // registering coroutine is dispatched. Method: mark, launch on an already cancelled
        // scope, and check the count is back to zero without registerCall running.
        val callScope = CoroutineScope(Job().apply { cancel() })
        repository.markRegistrationPending()
        assertTrue(repository.registering.value)

        var ran = false
        val job = callScope.launchMarkedRegistration(repository) { ran = true }
        job.join()

        assertFalse(ran)
        assertFalse(repository.registering.value)
    }

    @Test
    fun `a launched registration that ran releases no other registration's mark`() = runTest(
        testDispatcher,
    ) {
        // Goal: the helper releases a mark only for a coroutine that never ran. Method: model
        // Android 17's fallback: the launched registration fails and marks a retry in
        // onException. After the launched job ends, the retry's mark must still count; a
        // helper that released on every completion would take it.
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } throws IllegalStateException("Telecom rejected call")
        repository.markRegistrationPending()

        val job = launchMarkedRegistration(repository) {
            repository.registerCall(
                "Caller",
                Uri.parse("stream:call-id"),
                true,
                false,
                onRegistered = { error("Registration must not succeed") },
                onException = { repository.markRegistrationPending() },
            )
        }
        job.join()

        assertTrue(repository.registering.value)
        repository.releaseUnclaimedMark()
        assertFalse(repository.registering.value)
    }

    @Test
    fun `an unclaimed mark is released only once`() {
        // Goal: a release with no mark left (a registerCall without one has taken it over and
        // will release it) changes nothing and never counts below zero. Method: release twice.
        repository.markRegistrationPending()
        repository.releaseUnclaimedMark()
        assertFalse(repository.registering.value)

        repository.releaseUnclaimedMark()
        assertFalse(repository.registering.value)
    }

    @Test
    fun `a second registerCall during a call leaves the first one's state alone`() = runTest(
        testDispatcher,
    ) {
        // Goal: the early return for "already registered" releases only its own count. Method:
        // call registerCall again from inside the first call's Telecom scope.
        val callControlScope = registeredCallControlScope()
        var stateAfterSecond: Pair<Boolean, Boolean>? = null
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } coAnswers {
            arg<CallControlScope.() -> Unit>(5).invoke(callControlScope)
            repository.registerCall("Caller", Uri.parse("stream:call-id"), true, false)
            stateAfterSecond =
                (repository.currentCall.value is TelecomCall.Registered) to
                repository.registering.value
        }
        repository.markRegistrationPending()

        repository.registerCall("Caller", Uri.parse("stream:call-id"), true, false)

        assertEquals(true to true, stateAfterSecond)
        assertFalse(repository.registering.value)
        assertTrue(repository.currentCall.value is TelecomCall.None)
    }

    @Test
    fun `a failed registration with no retry is no longer registering`() = runTest(testDispatcher) {
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } throws IllegalStateException("Telecom rejected call")
        repository.markRegistrationPending()
        assertTrue(repository.registering.value)

        repository.registerCall("Caller", Uri.parse("stream:call-id"), true, false)

        assertFalse(repository.registering.value)
        assertTrue(repository.currentCall.value is TelecomCall.None)
    }

    private fun registeredCallControlScope(): CallControlScope =
        mockk<CallControlScope>(relaxed = true) {
            every { coroutineContext } returns EmptyCoroutineContext
            every { getCallId() } returns ParcelUuid(UUID.randomUUID())
            every { currentCallEndpoint } returns emptyFlow()
            every { availableEndpoints } returns emptyFlow()
            every { isMuted } returns emptyFlow()
        }

    @Test
    fun `registerCall rethrows coroutine cancellation without reporting failure`() = runTest(
        testDispatcher,
    ) {
        val cancellation = CancellationException("test cancelled")
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } throws cancellation
        val onException = mockk<(Exception) -> Unit>(relaxed = true)

        assertFailsWith<CancellationException> {
            repository.registerCall(
                "Caller",
                Uri.parse("stream:call-id"),
                true,
                false,
                onRegistered = {},
                onException = onException,
            )
        }

        verify(exactly = 0) { onException(any()) }
    }

    // ---------------------------------------------------------------------------------------
    // Fork fix 10: a call ended while core-telecom sets it up, or right after, is disconnected
    // from Telecom. The fake below stands for core-telecom 1.0.1's addCall: it waits for the
    // connection, runs the block, starts a callback coroutine of its own in the registration's
    // context (as CallSessionLegacy does) and returns only once the call is disconnected.
    // ---------------------------------------------------------------------------------------

    private inner class FakeTelecomCall {
        val connectionCreated = CompletableDeferred<Unit>()
        val sessionOver = CompletableDeferred<Unit>()
        var addCallCount = 0
        var onAnswer: (suspend (Int) -> Unit)? = null
        var onDisconnect: (suspend (DisconnectCause) -> Unit)? = null
        val controlScope: CallControlScope = mockk(relaxed = true) {
            every { coroutineContext } returns EmptyCoroutineContext
            every { getCallId() } returns ParcelUuid(UUID.randomUUID())
            every { currentCallEndpoint } returns flow { awaitCancellation() }
            every { availableEndpoints } returns flow { awaitCancellation() }
            every { isMuted } returns flow { awaitCancellation() }
            coEvery { disconnect(any()) } coAnswers {
                sessionOver.complete(Unit)
                CallControlResult.Success()
            }
        }

        suspend fun addCall(
            onAnswer: suspend (Int) -> Unit,
            onDisconnect: suspend (DisconnectCause) -> Unit,
            block: CallControlScope.() -> Unit,
        ) {
            addCallCount++
            this.onAnswer = onAnswer
            this.onDisconnect = onDisconnect
            connectionCreated.await()
            controlScope.block()
            CoroutineScope(currentCoroutineContext()).launch { awaitCancellation() }
            sessionOver.await()
        }
    }

    /** Each addCall takes the next fake. */
    private fun fakeTelecom(vararg calls: FakeTelecomCall) {
        val queue = ArrayDeque(calls.toList())
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } coAnswers {
            queue.removeFirst().addCall(arg(1), arg(2), arg(5))
        }
    }

    private fun CoroutineScope.launchRegistration(
        target: JetpackTelecomRepository = repository,
        onRegistered: () -> Unit = {},
        onException: (Exception) -> Unit = { throw AssertionError("Unexpected failure", it) },
    ): Job = launch {
        target.registerCall(
            "Caller",
            Uri.parse("sip:call"),
            false,
            false,
            onRegistered = onRegistered,
            onException = onException,
        )
    }

    private fun TestScope.recordStates(): List<TelecomCall> {
        val states = mutableListOf<TelecomCall>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            repository.currentCall.toList(states)
        }
        return states
    }

    private fun assertNoRegistrationLeft() {
        assertTrue(registrationsJob.children.none(), "A registration's coroutine is left")
    }

    @Test
    fun `a call cancelled while Telecom creates it is disconnected once it exists`() =
        runTest(testDispatcher) {
            // Goal: path A. The call's scope is cancelled while addCall waits for the
            // connection; the connection still arrives and must be disconnected, never
            // published. Method: cancel the registering job, then let the connection arrive.
            val telecomCall = FakeTelecomCall()
            fakeTelecom(telecomCall)
            val states = recordStates()
            var registered = false
            val job = launchRegistration(onRegistered = { registered = true })
            runCurrent()
            assertEquals(1, telecomCall.addCallCount)

            job.cancel()
            runCurrent()
            assertFalse(repository.registering.value)
            assertFalse(telecomCall.sessionOver.isCompleted)

            telecomCall.connectionCreated.complete(Unit)
            advanceUntilIdle()

            coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
            coVerify {
                telecomCall.controlScope.disconnect(
                    match { it.code == DisconnectCause.LOCAL },
                )
            }
            assertTrue(telecomCall.sessionOver.isCompleted)
            assertFalse(registered)
            assertTrue(states.none { it is TelecomCall.Registered })
            assertTrue(repository.currentCall.value is TelecomCall.None)
            assertNoRegistrationLeft()
        }

    @Test
    fun `end while Telecom creates the call disconnects it once it exists`() =
        runTest(testDispatcher) {
            // Goal: leaving while the registration is in flight ends it without a cancel.
            // Method: end, then let the connection arrive; registerCall returns by itself.
            val telecomCall = FakeTelecomCall()
            fakeTelecom(telecomCall)
            val states = recordStates()
            var registered = false
            val job = launchRegistration(onRegistered = { registered = true })
            runCurrent()

            repository.end()
            telecomCall.connectionCreated.complete(Unit)
            advanceUntilIdle()

            assertTrue(job.isCompleted)
            assertFalse(job.isCancelled)
            coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
            assertFalse(registered)
            assertTrue(states.none { it is TelecomCall.Registered })
            assertFalse(repository.registering.value)
            assertNoRegistrationLeft()
        }

    @Test
    fun `a registered call left and cancelled at once is still disconnected`() =
        runTest(testDispatcher) {
            // Goal: path B. A leave sends the Disconnect action and ends the registration, and
            // the call's scope is cancelled before anything runs. Method: do all three with no
            // dispatch in between; the call must be disconnected exactly once.
            val telecomCall = FakeTelecomCall()
            telecomCall.connectionCreated.complete(Unit)
            fakeTelecom(telecomCall)
            var registered = false
            val job = launchRegistration(onRegistered = { registered = true })
            runCurrent()
            assertTrue(registered)
            val call = repository.currentCall.value as TelecomCall.Registered

            assertTrue(
                call.processAction(
                    TelecomCallAction.Disconnect(
                        DisconnectCause(DisconnectCause.LOCAL),
                        InteractionSource.PHONE,
                    ),
                ),
            )
            repository.end()
            job.cancel()
            advanceUntilIdle()

            coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
            assertTrue(telecomCall.sessionOver.isCompleted)
            assertTrue(repository.currentCall.value is TelecomCall.None)
            assertFalse(repository.registering.value)
            assertNoRegistrationLeft()
        }

    @Test
    fun `a failure after end is not reported`() = runTest(testDispatcher) {
        // Goal: Android 17's fallback registers again from onException; a call that was left
        // must not be. Method: end while addCall waits, then let it fail as a timeout would.
        val telecomRefuses = CompletableDeferred<Unit>()
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } coAnswers {
            telecomRefuses.await()
            throw IllegalStateException("Telecom timed out")
        }
        val onException = mockk<(Exception) -> Unit>(relaxed = true)
        val job = launchRegistration(onException = onException)
        runCurrent()

        repository.end()
        telecomRefuses.complete(Unit)
        advanceUntilIdle()

        assertTrue(job.isCompleted)
        verify(exactly = 0) { onException(any()) }
        assertFalse(repository.registering.value)
        assertNoRegistrationLeft()
    }

    @Test
    fun `Telecom's answer and disconnect after end do not reach the call`() =
        runTest(testDispatcher) {
            // Goal: callbacks for a call that was left must not send Accept or build a new
            // Call for its cid. Method: register, end, then deliver both callbacks before the
            // disconnect has run.
            val telecomCall = FakeTelecomCall()
            telecomCall.connectionCreated.complete(Unit)
            fakeTelecom(telecomCall)
            launchRegistration()
            runCurrent()
            assertTrue(repository.currentCall.value is TelecomCall.Registered)

            repository.end()
            telecomCall.onAnswer?.invoke(CallAttributesCompat.CALL_TYPE_AUDIO_CALL)
            telecomCall.onDisconnect?.invoke(DisconnectCause(DisconnectCause.REMOTE))
            // core-telecom ends the session after its disconnect callback, whatever it did.
            telecomCall.sessionOver.complete(Unit)
            advanceUntilIdle()

            verify(exactly = 0) { incomingCallTelecomAction.onAnswer(any()) }
            verify(exactly = 0) { incomingCallTelecomAction.onDisconnect(any()) }
            assertNoRegistrationLeft()
        }

    @Test
    fun `Telecom's disconnect before end reaches the call`() = runTest(testDispatcher) {
        // Goal: the pair of the test above: without a leave, Telecom's disconnect (a headset
        // button, a SIM call) still ends the call in the app. Method: deliver it while
        // registered and let the session end.
        val telecomCall = FakeTelecomCall()
        telecomCall.connectionCreated.complete(Unit)
        fakeTelecom(telecomCall)
        val job = launchRegistration()
        runCurrent()

        telecomCall.onDisconnect?.invoke(DisconnectCause(DisconnectCause.REMOTE))
        assertTrue(repository.currentCall.value is TelecomCall.Unregistered)
        telecomCall.sessionOver.complete(Unit)
        advanceUntilIdle()

        verify(exactly = 1) { incomingCallTelecomAction.onDisconnect(any()) }
        // core-telecom disconnects the Connection after this callback; we must not again.
        coVerify(exactly = 0) { telecomCall.controlScope.disconnect(any()) }
        assertTrue(job.isCompleted)
        assertNoRegistrationLeft()
    }

    @Test
    fun `a second registration on the repository outlives the first one's end`() =
        runTest(testDispatcher) {
            // Goal: the ended signal is per registration (Android 17's fallback registers again
            // on the same repository). Method: end the first, then register again and check the
            // second is published and not disconnected.
            val first = FakeTelecomCall()
            val second = FakeTelecomCall()
            first.connectionCreated.complete(Unit)
            second.connectionCreated.complete(Unit)
            fakeTelecom(first, second)
            launchRegistration()
            runCurrent()
            repository.end()
            advanceUntilIdle()
            coVerify(exactly = 1) { first.controlScope.disconnect(any()) }

            var registered = false
            val job = launchRegistration(onRegistered = { registered = true })
            advanceUntilIdle()

            assertTrue(registered)
            assertTrue(repository.currentCall.value is TelecomCall.Registered)
            coVerify(exactly = 0) { second.controlScope.disconnect(any()) }
            assertFalse(job.isCompleted)

            job.cancel()
            advanceUntilIdle()
            coVerify(exactly = 1) { second.controlScope.disconnect(any()) }
            assertNoRegistrationLeft()
        }

    @Test
    fun `a registration marked before end registers nothing`() = runTest(testDispatcher) {
        // Goal: a call left between the mark and the registering coroutine's start must not
        // reach Telecom. Method: mark, end, then run registerCall.
        repository.markRegistrationPending()
        repository.end()

        launchRegistration()
        advanceUntilIdle()

        coVerify(exactly = 0) { callsManager.addCall(any(), any(), any(), any(), any(), any()) }
        assertFalse(repository.registering.value)
    }

    @Test
    fun `a redial waits for the ending call before asking Telecom`() = runTest(testDispatcher) {
        // Goal: two connections are never pending at once. Method: end a call still waiting
        // for its connection, start one on another repository, and check its addCall comes
        // only once the first call is over.
        val first = FakeTelecomCall()
        val second = FakeTelecomCall()
        fakeTelecom(first, second)
        val redial = newRepository()
        launchRegistration()
        runCurrent()
        repository.end()

        launchRegistration(target = redial)
        advanceTimeBy(TelecomRegistrations.ENDING_WAIT_MS_MAX / 2)
        assertEquals(0, second.addCallCount)

        first.connectionCreated.complete(Unit)
        runCurrent()
        assertTrue(first.sessionOver.isCompleted)
        assertEquals(1, second.addCallCount)

        redial.end()
        second.connectionCreated.complete(Unit)
        advanceUntilIdle()
        assertNoRegistrationLeft()
    }

    @Test
    fun `a redial waits for an ending call at most the limit`() = runTest(testDispatcher) {
        // Goal: a Telecom that never creates the first connection must not block the next
        // call. Method: end a call whose connection never comes; the redial goes ahead once
        // the limit has passed, not before.
        val first = FakeTelecomCall()
        val second = FakeTelecomCall()
        fakeTelecom(first, second)
        val redial = newRepository()
        launchRegistration()
        runCurrent()
        repository.end()

        launchRegistration(target = redial)
        advanceTimeBy(TelecomRegistrations.ENDING_WAIT_MS_MAX - 1)
        assertEquals(0, second.addCallCount)
        advanceTimeBy(2)
        assertEquals(1, second.addCallCount)

        first.connectionCreated.complete(Unit)
        second.connectionCreated.complete(Unit)
        advanceUntilIdle()
        // Only the first was left.
        coVerify(exactly = 1) { first.controlScope.disconnect(any()) }
        coVerify(exactly = 0) { second.controlScope.disconnect(any()) }
        redial.end()
        advanceUntilIdle()
        assertNoRegistrationLeft()
    }
}
