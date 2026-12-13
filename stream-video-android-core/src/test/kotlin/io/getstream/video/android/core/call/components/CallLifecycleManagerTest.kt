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

package io.getstream.video.android.core.call.components

import io.getstream.video.android.core.CallLeaveReason
import io.getstream.video.android.core.StreamVideoClient
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.Test

class CallLifecycleManagerTest {

    private val testScope = TestScope(StandardTestDispatcher())
    private val media = mockk<CallMediaManager>(relaxed = true)
    private val callRegistry = mockk<ClientCallRegistry>(relaxed = true)
    private val clientImpl = mockk<StreamVideoClient>(relaxed = true) {
        every { scope } returns testScope
    }

    private fun manager() = CallLifecycleManager(
        clientImpl = clientImpl,
        sessionManager = mockk(relaxed = true),
        scopeProvider = mockk(relaxed = true),
        callRegistry = callRegistry,
        shutDownJobs = {},
        state = mockk(relaxed = true),
        callAnalytics = mockk(relaxed = true),
        statsReporter = mockk(relaxed = true),
        media = media,
        iceMonitor = mockk(relaxed = true),
        sessionMonitor = { mockk(relaxed = true) },
        connectivityMonitor = { mockk(relaxed = true) },
        type = "default",
        id = "call-id",
    )

    @Test
    fun `leaving stops the capture and routing setup before the call is detached`() {
        // Goal: detach disconnects the call from Telecom, and a routing setup still running
        // would take that for Telecom dropping the call and start AudioSwitch. Method: leave,
        // then check disableLocalCapture (which stops the setup) ran before detach.
        manager().leave(CallLeaveReason.Custom("user"))

        verifyOrder {
            media.disableLocalCapture()
            callRegistry.detach()
        }
    }

    @Test
    fun `a second leave does nothing`() {
        // Goal: the leave guard runs teardown once. Method: leave twice, count the calls.
        val manager = manager()

        manager.leave(CallLeaveReason.Custom("user"))
        manager.leave(CallLeaveReason.Custom("user"))

        verify(exactly = 1) { media.disableLocalCapture() }
        verify(exactly = 1) { callRegistry.detach() }
    }
}
