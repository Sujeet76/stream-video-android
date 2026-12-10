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

package io.getstream.video.android.core.audio

import android.net.Uri
import android.os.Build
import android.os.ParcelUuid
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallEndpointCompat
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import io.mockk.mockk
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.O_MR1])
class TelecomAudioRouterTest {

    private val speaker = endpoint(CallEndpointCompat.TYPE_SPEAKER, "Speaker", 1)
    private val earpiece = endpoint(CallEndpointCompat.TYPE_EARPIECE, "Earpiece", 2)
    private val storm = endpoint(CallEndpointCompat.TYPE_BLUETOOTH, "STORMCALL3+", 3)
    private val airdopes = endpoint(CallEndpointCompat.TYPE_BLUETOOTH, "Airdopes 141", 4)

    private val actions = Channel<TelecomCallAction>(Channel.UNLIMITED)

    private var devices: List<StreamAudioDevice> = emptyList()
    private var selected: StreamAudioDevice? = null

    @Test
    fun `lists each Bluetooth headset by its name, headsets first, and Telecom's route as selected`() = runTest {
        val call =
            MutableStateFlow<TelecomCall>(
                registered(current = airdopes, speaker, earpiece, storm, airdopes),
            )
        router(call).start()
        runCurrent()

        assertEquals(
            listOf("STORMCALL3+", "Airdopes 141", "Earpiece", "Speakerphone"),
            devices.map { it.name },
        )
        assertEquals(listOf("STORMCALL3+", "Airdopes 141"), devices.take(2).map { it.audio.name })
        assertEquals("Airdopes 141", selected?.name)
    }

    @Test
    fun `a pick asks Telecom for that exact headset, shows at once, then follows Telecom`() = runTest {
        val call =
            MutableStateFlow<TelecomCall>(
                registered(current = airdopes, speaker, earpiece, storm, airdopes),
            )
        val router = router(call)
        router.start()
        runCurrent()

        val stormDevice = devices.first { it.name == "STORMCALL3+" }
        router.select(stormDevice)
        runCurrent()

        // Shown before Telecom moves.
        assertEquals(stormDevice, selected)
        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(storm.identifier),
            actions.tryReceive().getOrNull(),
        )

        call.value = (call.value as TelecomCall.Registered).copy(currentCallEndpoint = storm)
        runCurrent()
        assertEquals(stormDevice, selected)
        assertNull(actions.tryReceive().getOrNull())
    }

    @Test
    fun `a pick of the current route is still sent while an earlier pick is on its way`() = runTest {
        val call =
            MutableStateFlow<TelecomCall>(registered(current = storm, speaker, earpiece, storm))
        val router = router(call)
        router.start()
        runCurrent()

        // The speaker is sent; Telecom has not moved yet when the headset is picked back.
        router.select(devices.first { it is StreamAudioDevice.Speakerphone })
        runCurrent()
        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(speaker.identifier),
            actions.tryReceive().getOrNull(),
        )
        val headset = devices.first { it.name == "STORMCALL3+" }
        router.select(headset)
        runCurrent()

        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(storm.identifier),
            actions.tryReceive().getOrNull(),
        )
        assertEquals(headset, selected)
    }

    @Test
    fun `a pick Telecom does not take goes back to Telecom's route after the timeout`() = runTest {
        val call = MutableStateFlow<TelecomCall>(registered(current = earpiece, speaker, earpiece))
        val router = router(call)
        router.start()
        runCurrent()

        router.select(devices.first { it is StreamAudioDevice.Speakerphone })
        runCurrent()
        assertEquals("Speakerphone", selected?.name)

        advanceTimeBy(TelecomAudioRouter.SWITCH_TIMEOUT.inWholeMilliseconds + 1)
        runCurrent()
        assertEquals("Earpiece", selected?.name)
    }

    @Test
    fun `a pick of the current route sends nothing to Telecom`() = runTest {
        val call = MutableStateFlow<TelecomCall>(registered(current = earpiece, speaker, earpiece))
        val router = router(call)
        router.start()
        runCurrent()

        router.select(devices.first { it is StreamAudioDevice.Earpiece })
        runCurrent()

        assertNull(actions.tryReceive().getOrNull())
        assertEquals("Earpiece", selected?.name)
    }

    @Test
    fun `a pick made before Telecom lists the device is sent once it appears`() = runTest {
        val call = MutableStateFlow<TelecomCall>(TelecomCall.None)
        val router = router(call)
        router.start()
        runCurrent()

        router.select(StreamAudioDevice.Speakerphone(audio = mockk()))
        runCurrent()
        assertNull(actions.tryReceive().getOrNull())

        advanceTimeBy(1_000)
        call.value = registered(current = earpiece, speaker, earpiece)
        runCurrent()

        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(speaker.identifier),
            actions.tryReceive().getOrNull(),
        )
    }

    @Test
    fun `a Bluetooth headset built without its name goes to the first headset`() = runTest {
        val call =
            MutableStateFlow<TelecomCall>(registered(current = earpiece, earpiece, storm, airdopes))
        val router = router(call)
        router.start()
        runCurrent()

        router.select(StreamAudioDevice.BluetoothHeadset(audio = mockk()))
        runCurrent()

        assertEquals(
            TelecomCallAction.SwitchAudioEndpoint(storm.identifier),
            actions.tryReceive().getOrNull(),
        )
    }

    @Test
    fun `stop leaves the routes alone`() = runTest {
        val call = MutableStateFlow<TelecomCall>(registered(current = earpiece, speaker, earpiece))
        val router = router(call)
        router.start()
        runCurrent()
        router.stop()

        call.value = registered(current = speaker, speaker, earpiece, storm)
        runCurrent()

        assertEquals(2, devices.size)
        assertEquals("Earpiece", selected?.name)
    }

    private fun TestScope.router(call: MutableStateFlow<TelecomCall>) = TelecomAudioRouter(
        scope = backgroundScope,
        telecomCall = call,
        onRoutes = { list, pick ->
            devices = list
            selected = pick
        },
    )

    private fun registered(current: CallEndpointCompat?, vararg available: CallEndpointCompat) =
        TelecomCall.Registered(
            id = ParcelUuid.fromString("00000000-0000-0000-0000-000000000001"),
            callAttributes = CallAttributesCompat(
                displayName = "Test",
                address = Uri.parse("sip:test"),
                direction = CallAttributesCompat.DIRECTION_OUTGOING,
                callType = CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
                callCapabilities = 0,
            ),
            isActive = true,
            isOnHold = false,
            isMuted = false,
            errorCode = null,
            currentCallEndpoint = current,
            availableCallEndpoints = available.toList(),
            actionSource = actions,
        )

    private fun endpoint(type: Int, name: String, id: Int) = CallEndpointCompat(
        name,
        type,
        ParcelUuid.fromString("00000000-0000-0000-0000-%012d".format(id)),
    )
}
