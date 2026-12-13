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
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import io.getstream.video.android.core.notifications.internal.telecom.IncomingCallTelecomAction
import io.getstream.video.android.model.StreamCallId
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.test.StandardTestDispatcher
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

    private lateinit var callsManager: CallsManager
    private lateinit var repository: JetpackTelecomRepository

    @Before
    fun setup() {
        callsManager = mockk()
        repository = JetpackTelecomRepository(
            callsManager = callsManager,
            callId = StreamCallId("default", "call-id"),
            incomingCallTelecomAction = mockk<IncomingCallTelecomAction>(relaxed = true),
        )
    }

    @Test
    fun `registerCall invokes callback after Telecom enters call scope`() = runTest {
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
    fun `registerCall buffers actions until collector starts`() = runTest {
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
    fun `registerCall reports non-cancellation failures`() = runTest {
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
        runTest {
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
    fun `a mark whose registration never runs is released`() = runTest {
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
    fun `a launched registration that ran releases no other registration's mark`() = runTest {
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
    fun `a second registerCall during a call leaves the first one's state alone`() = runTest {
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
    fun `a failed registration with no retry is no longer registering`() = runTest {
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
    fun `registerCall rethrows coroutine cancellation without reporting failure`() = runTest {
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
}
