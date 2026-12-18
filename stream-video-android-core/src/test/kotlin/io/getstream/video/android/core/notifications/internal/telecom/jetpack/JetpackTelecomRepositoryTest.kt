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
import androidx.core.telecom.CallException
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
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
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
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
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

    private fun newRepository(
        target: TelecomRegistrations = registrations,
        callId: StreamCallId = StreamCallId("default", "call-id"),
    ) = JetpackTelecomRepository(
        callsManager = callsManager,
        callId = callId,
        incomingCallTelecomAction = incomingCallTelecomAction,
        registrations = target,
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
    fun `a cancelled Telecom part ends the registration without reporting failure`() = runTest(
        testDispatcher,
    ) {
        // Goal: the Telecom part runs in its own job; its cancellation (a disconnect Telecom
        // never answered) is not the caller's, and is no failure to fall back from. Method:
        // addCall throws a CancellationException while the caller is active.
        val cancellation = CancellationException("test cancelled")
        coEvery {
            callsManager.addCall(any(), any(), any(), any(), any(), any())
        } throws cancellation
        val onException = mockk<(Exception) -> Unit>(relaxed = true)

        repository.registerCall(
            "Caller",
            Uri.parse("stream:call-id"),
            true,
            false,
            onRegistered = {},
            onException = onException,
        )

        verify(exactly = 0) { onException(any()) }
        assertFalse(repository.registering.value)
        assertNoRegistrationLeft()
    }

    // ---------------------------------------------------------------------------------------
    // Fork fix 10: a call ended while core-telecom sets it up, or right after, is disconnected
    // from Telecom. The fake below stands for core-telecom 1.0.1's addCall: it waits for the
    // connection, runs the block, starts a callback coroutine of its own in the registration's
    // context (as CallSessionLegacy does) and returns only once the call is disconnected.
    // ---------------------------------------------------------------------------------------

    private inner class FakeTelecomCall(
        mutedStates: Flow<Boolean> = flow { awaitCancellation() },
        /** What core-telecom's disconnect does; by default it ends the session at once. */
        disconnectAnswer: suspend FakeTelecomCall.() -> CallControlResult = {
            sessionOver.complete(Unit)
            CallControlResult.Success()
        },
    ) {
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
            every { isMuted } returns mutedStates
            coEvery { disconnect(any()) } coAnswers { disconnectAnswer() }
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

    /** A main thread that runs nothing until the test lets it (still in createConnection). */
    private class HeldDispatcher : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            tasks.addLast(block)
        }

        fun runAll() {
            while (tasks.isNotEmpty()) tasks.removeFirst().run()
        }
    }

    @Test
    fun `a collector that throws neither leaks the call nor stops its disconnect`() =
        runTest(testDispatcher) {
            // Goal: one call coroutine failing must not cancel addCall (path B again) nor the
            // coroutine that disconnects a left call, and must not surface from registerCall.
            // Method: the mute collector throws while registered; then leave.
            val telecomCall = FakeTelecomCall(
                mutedStates = flow { throw IllegalStateException("collector failed") },
            )
            telecomCall.connectionCreated.complete(Unit)
            fakeTelecom(telecomCall)
            val onException = mockk<(Exception) -> Unit>(relaxed = true)
            val job = launchRegistration(onException = onException)
            runCurrent()
            assertTrue(repository.currentCall.value is TelecomCall.Registered)
            assertFalse(telecomCall.sessionOver.isCompleted)

            repository.end()
            advanceUntilIdle()

            coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
            assertTrue(job.isCompleted)
            assertFalse(job.isCancelled)
            verify(exactly = 0) { onException(any()) }
            assertNoRegistrationLeft()
        }

    @Test
    fun `a disconnect Telecom never answers is given up after the limit`() =
        runTest(testDispatcher) {
            // Goal: from Android 14 core-telecom waits for the platform's answer with no bound;
            // a registration must not stay pinned (and make every redial wait). Method: the
            // disconnect never returns; the registration is over just after the limit.
            val telecomCall = FakeTelecomCall(disconnectAnswer = { awaitCancellation() })
            telecomCall.connectionCreated.complete(Unit)
            fakeTelecom(telecomCall)
            val job = launchRegistration()
            runCurrent()

            repository.end()
            advanceTimeBy(JetpackTelecomRepository.DISCONNECT_TIMEOUT_MS_MAX - 1)
            assertTrue(registrationsJob.children.any())
            advanceTimeBy(2)
            runCurrent()

            assertNoRegistrationLeft()
            assertTrue(job.isCompleted)
            assertFalse(repository.registering.value)
        }

    @Test
    fun `a disconnect Telecom refuses still ends the registration`() = runTest(testDispatcher) {
        // Goal: core-telecom ends the session after a disconnect whatever its result; an error
        // must not keep the registration. Method: the disconnect returns an error.
        val telecomCall = FakeTelecomCall(
            disconnectAnswer = {
                sessionOver.complete(Unit)
                CallControlResult.Error(CallException.ERROR_UNKNOWN)
            },
        )
        telecomCall.connectionCreated.complete(Unit)
        fakeTelecom(telecomCall)
        val job = launchRegistration()
        runCurrent()

        repository.end()
        advanceUntilIdle()

        coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
        assertTrue(job.isCompleted)
        assertTrue(repository.currentCall.value is TelecomCall.None)
        assertNoRegistrationLeft()
    }

    @Test
    fun `a call left as Telecom hands it over is never published`() = runTest(testDispatcher) {
        // Goal: a leave landing inside the addCall block, before the check, publishes nothing.
        // Method: end from the fake's getCallId.
        val telecomCall = FakeTelecomCall()
        every { telecomCall.controlScope.getCallId() } answers {
            repository.end()
            ParcelUuid(UUID.randomUUID())
        }
        telecomCall.connectionCreated.complete(Unit)
        fakeTelecom(telecomCall)
        val states = recordStates()
        var registered = false
        launchRegistration(onRegistered = { registered = true })
        advanceUntilIdle()

        assertFalse(registered)
        assertTrue(states.none { it is TelecomCall.Registered })
        coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
        assertNoRegistrationLeft()
    }

    @Test
    fun `a call left while it is published is taken back`() = runTest(testDispatcher) {
        // Goal: a leave between the check and onRegistered's end does not leave the call
        // published until the disconnect runs. Method: end from onRegistered while the end
        // dispatcher holds the disconnect; the state is taken back before it runs.
        val mainThread = HeldDispatcher()
        val target = newRepository(
            TelecomRegistrations(
                scope = CoroutineScope(registrationsJob + testDispatcher),
                endDispatcher = mainThread,
            ),
        )
        val telecomCall = FakeTelecomCall()
        telecomCall.connectionCreated.complete(Unit)
        fakeTelecom(telecomCall)
        var registered = false
        launchRegistration(target = target, onRegistered = {
            registered = true
            target.end()
        })
        runCurrent()

        assertTrue(registered)
        coVerify(exactly = 0) { telecomCall.controlScope.disconnect(any()) }
        assertTrue(target.currentCall.value is TelecomCall.None)

        mainThread.runAll()
        advanceUntilIdle()
        coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
        assertNoRegistrationLeft()
    }

    @Test
    fun `every disconnect waits for the end dispatcher`() = runTest(testDispatcher) {
        // Goal: a disconnect never lands while Telecom is still in createConnection, whether it
        // comes from the leave's Disconnect action or from the ended signal. Method: the end
        // dispatcher holds its work (the main thread still busy) while the registration's
        // dispatcher runs freely; nothing is disconnected until the end dispatcher runs.
        val mainThread = HeldDispatcher()
        val heldRegistrations = TelecomRegistrations(
            scope = CoroutineScope(registrationsJob + testDispatcher),
            endDispatcher = mainThread,
        )
        val target = newRepository(heldRegistrations)
        val telecomCall = FakeTelecomCall()
        telecomCall.connectionCreated.complete(Unit)
        fakeTelecom(telecomCall)
        val job = launchRegistration(target = target)
        runCurrent()
        val call = target.currentCall.value as TelecomCall.Registered

        assertTrue(
            call.processAction(
                TelecomCallAction.Disconnect(
                    DisconnectCause(DisconnectCause.LOCAL),
                    InteractionSource.PHONE,
                ),
            ),
        )
        target.end()
        runCurrent()
        coVerify(exactly = 0) { telecomCall.controlScope.disconnect(any()) }

        mainThread.runAll()
        advanceUntilIdle()

        coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
        assertTrue(job.isCompleted)
        assertNoRegistrationLeft()
    }

    // ---------------------------------------------------------------------------------------
    // Fork fix 10, second line of defence: the process-wide list of live registrations, which
    // the app checks against the calls the client still has, and ending one by cid.
    // ---------------------------------------------------------------------------------------

    @Test
    fun `a registration is live from its start until it is left`() = runTest(testDispatcher) {
        // Goal: the list holds a call from before Telecom has created it until the leave, so
        // the app sees every registration it could have to end. Method: register, check while
        // waiting for the connection and while registered, then leave.
        val telecomCall = FakeTelecomCall()
        fakeTelecom(telecomCall)
        assertEquals(emptyList(), registrations.liveCids.value)

        launchRegistration()
        runCurrent()
        assertEquals(listOf("default:call-id"), registrations.liveCids.value)

        telecomCall.connectionCreated.complete(Unit)
        runCurrent()
        assertTrue(repository.currentCall.value is TelecomCall.Registered)
        assertEquals(listOf("default:call-id"), registrations.liveCids.value)

        repository.end()
        // Out of the list at once, before the disconnect has run: it ends by itself.
        assertEquals(emptyList(), registrations.liveCids.value)
        advanceUntilIdle()
        assertNoRegistrationLeft()
    }

    @Test
    fun `endLive disconnects a registration nobody left`() = runTest(testDispatcher) {
        // Goal: the app can end a registration whose call the client dropped without leaving
        // it, through the same path as a leave. Method: register, end by cid, check one LOCAL
        // disconnect, the registration over and nothing reported.
        val telecomCall = FakeTelecomCall()
        telecomCall.connectionCreated.complete(Unit)
        fakeTelecom(telecomCall)
        val onException = mockk<(Exception) -> Unit>(relaxed = true)
        val job = launchRegistration(onException = onException)
        runCurrent()
        assertTrue(repository.currentCall.value is TelecomCall.Registered)

        assertEquals(1, registrations.endLive("default:call-id"))
        advanceUntilIdle()

        coVerify(exactly = 1) {
            telecomCall.controlScope.disconnect(match { it.code == DisconnectCause.LOCAL })
        }
        assertTrue(job.isCompleted)
        assertFalse(job.isCancelled)
        assertTrue(repository.currentCall.value is TelecomCall.None)
        assertFalse(repository.registering.value)
        assertEquals(emptyList(), registrations.liveCids.value)
        verify(exactly = 0) { onException(any()) }
        assertNoRegistrationLeft()
    }

    @Test
    fun `endLive while Telecom creates the call disconnects it once it exists`() =
        runTest(testDispatcher) {
            // Goal: ending by cid behaves as a leave for a call Telecom has not created yet.
            // Method: end by cid while addCall waits, then let the connection arrive.
            val telecomCall = FakeTelecomCall()
            fakeTelecom(telecomCall)
            var registered = false
            val job = launchRegistration(onRegistered = { registered = true })
            runCurrent()

            assertEquals(1, registrations.endLive("default:call-id"))
            telecomCall.connectionCreated.complete(Unit)
            advanceUntilIdle()

            assertFalse(registered)
            coVerify(exactly = 1) { telecomCall.controlScope.disconnect(any()) }
            assertTrue(job.isCompleted)
            assertNoRegistrationLeft()
        }

    @Test
    fun `endLive ends only the given call`() = runTest(testDispatcher) {
        // Goal: ending one cid never touches another call's registration, and an unknown cid
        // ends nothing. Method: two registrations on two repositories; end one, then an
        // unknown cid.
        val first = FakeTelecomCall()
        val second = FakeTelecomCall()
        first.connectionCreated.complete(Unit)
        second.connectionCreated.complete(Unit)
        fakeTelecom(first, second)
        val other = newRepository(callId = StreamCallId("default", "other"))
        launchRegistration()
        runCurrent()
        val otherJob = launchRegistration(target = other)
        runCurrent()
        assertEquals(
            listOf("default:call-id", "default:other"),
            registrations.liveCids.value,
        )

        assertEquals(0, registrations.endLive("default:unknown"))
        assertEquals(1, registrations.endLive("default:call-id"))
        advanceUntilIdle()

        coVerify(exactly = 1) { first.controlScope.disconnect(any()) }
        coVerify(exactly = 0) { second.controlScope.disconnect(any()) }
        assertEquals(listOf("default:other"), registrations.liveCids.value)
        assertTrue(other.currentCall.value is TelecomCall.Registered)
        assertFalse(otherJob.isCompleted)

        other.end()
        advanceUntilIdle()
        assertEquals(emptyList(), registrations.liveCids.value)
        assertNoRegistrationLeft()
    }

    @Test
    fun `a registration that never reaches Telecom is never live after it is over`() =
        runTest(testDispatcher) {
            // Goal: no stale entry from a registration that was left before it started or that
            // Telecom refused. Method: a mark ended before registerCall runs, then a failure.
            repository.markRegistrationPending()
            repository.end()
            launchRegistration()
            runCurrent()
            assertEquals(emptyList(), registrations.liveCids.value)

            coEvery {
                callsManager.addCall(any(), any(), any(), any(), any(), any())
            } throws IllegalStateException("Telecom rejected call")
            launchRegistration(onException = {})
            advanceUntilIdle()

            assertEquals(emptyList(), registrations.liveCids.value)
            assertFalse(repository.registering.value)
            assertNoRegistrationLeft()
        }

    @Test
    fun `endLive ends every registration of the cid`() = runTest(testDispatcher) {
        // Goal: two registrations for one cid (a second Call's repository for the same cid) are
        // listed once and both ended by one endLive. Method: two repositories with the same cid.
        val first = FakeTelecomCall()
        val second = FakeTelecomCall()
        first.connectionCreated.complete(Unit)
        second.connectionCreated.complete(Unit)
        fakeTelecom(first, second)
        val sameCid = newRepository()
        launchRegistration()
        runCurrent()
        launchRegistration(target = sameCid)
        runCurrent()
        assertEquals(listOf("default:call-id"), registrations.liveCids.value)

        assertEquals(2, registrations.endLive("default:call-id"))
        advanceUntilIdle()

        coVerify(exactly = 1) { first.controlScope.disconnect(any()) }
        coVerify(exactly = 1) { second.controlScope.disconnect(any()) }
        assertEquals(emptyList(), registrations.liveCids.value)
        assertNoRegistrationLeft()
    }

    @Test
    fun `endLive does not count a registration that finished meanwhile`() {
        // Goal: endLive counts only what it ended, so the app does not report a registration
        // that was over by itself. Method: ending the first entry finishes the second one (as
        // a normal hang-up racing the sweep would); only the first is counted and ended.
        val target = TelecomRegistrations(
            scope = CoroutineScope(registrationsJob + testDispatcher),
            endDispatcher = testDispatcher,
        )
        val firstKey = Any()
        val secondKey = Any()
        val endedKeys = mutableListOf<Any>()
        target.trackLive(firstKey, "default:call-id") {
            endedKeys += firstKey
            target.untrackLive(secondKey)
        }
        target.trackLive(secondKey, "default:call-id") { endedKeys += secondKey }

        assertEquals(1, target.endLive("default:call-id"))
        assertEquals(listOf(firstKey), endedKeys)
        assertEquals(emptyList(), target.liveCids.value)
        assertEquals(0, target.endLive("default:call-id"))
    }
}
