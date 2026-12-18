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

package io.getstream.video.android.core.notifications.internal.telecom

import android.content.Context
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfig
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfigRegistry
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.test.Test

class TelecomCallControllerLeaveTest {

    @Test
    fun `leaveCall ends the registration whatever its state`() {
        // Goal: a registration still waiting for Telecom (not Registered, so no Disconnect
        // action can reach it) is ended by a leave too (fork fix 10). Method: a call whose
        // repository is in no Registered state and whose config would skip every action.
        val repository = mockk<JetpackTelecomRepository>(relaxed = true)
        every { repository.currentCall } returns MutableStateFlow(TelecomCall.None)
        val callState = mockk<CallState>(relaxed = true)
        every { callState.jetpackTelecomRepository } returns repository
        val configRegistry = mockk<CallServiceConfigRegistry>(relaxed = true)
        every { configRegistry.get(any()) } returns CallServiceConfig(enableTelecom = false)
        val client = mockk<StreamVideoClient>(relaxed = true)
        every { client.callServiceConfigRegistry } returns configRegistry
        val call = mockk<Call>(relaxed = true)
        every { call.state } returns callState
        every { call.client } returns client

        TelecomCallController(mockk<Context>(relaxed = true)).leaveCall(call)

        verify(exactly = 1) { repository.end() }
    }
}
