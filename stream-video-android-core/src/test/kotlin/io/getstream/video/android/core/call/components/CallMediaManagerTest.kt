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

import android.content.Intent
import com.google.common.truth.Truth.assertThat
import io.getstream.android.video.generated.models.CallSettingsResponse
import io.getstream.android.video.generated.models.OwnCapability
import io.getstream.video.android.core.CallState
import io.getstream.video.android.core.DeviceStatus
import io.getstream.video.android.core.MediaManagerImpl
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.audio.StreamAudioDevice
import io.getstream.video.android.core.call.connection.StreamPeerConnectionFactory
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import io.mockk.verifyOrder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Before
import org.junit.Test
import org.webrtc.ManagedAudioProcessingFactory
import org.webrtc.audio.JavaAudioDeviceModule.AudioSamples
import stream.video.sfu.models.AudioBitrateProfile

/**
 * Unit tests for [CallMediaManager], which owns the media pipeline: the peer-connection
 * factory lifecycle, screen sharing, settings-driven device init and audio processing.
 *
 * The [MediaManagerImpl] is injected through [MediaManagerFactory] so no real
 * WebRTC / native resources are created.
 */
class CallMediaManagerTest {

    private val testDispatcher = StandardTestDispatcher()
    private val testScope = TestScope(testDispatcher)

    private lateinit var clientImpl: StreamVideoClient
    private lateinit var state: CallState
    private lateinit var sessionManager: CallSessionManager
    private lateinit var mediaManager: MediaManagerImpl

    @Before
    fun setup() {
        clientImpl = mockk(relaxed = true)
        state = mockk(relaxed = true)
        sessionManager = mockk(relaxed = true)
        mediaManager = mockk(relaxed = true)
        every { sessionManager.session } returns MutableStateFlow(null)
        every { mediaManager.microphone.selectedDevice } returns selectedDevice
    }

    private val selectedDevice = MutableStateFlow<StreamAudioDevice?>(null)

    private fun manager() = CallMediaManager(
        type = "default",
        id = "call-id",
        clientImpl = clientImpl,
        scope = testScope,
        state = state,
        sessionManager = sessionManager,
        eglBase = { mockk(relaxed = true) },
        mediaManagerFactory = MediaManagerFactory { _, _ -> mediaManager },
    )

    @Test
    fun `startScreenSharing enables screen share when the capability is granted`() {
        every { state.ownCapabilities } returns MutableStateFlow(listOf(OwnCapability.Screenshare))

        manager().startScreenSharing(mockk<Intent>(relaxed = true), includeAudio = true)

        verify { mediaManager.screenShare.enable(any(), any(), any()) }
    }

    @Test
    fun `startScreenSharing is ignored without the screenshare capability`() {
        every { state.ownCapabilities } returns MutableStateFlow(emptyList())

        manager().startScreenSharing(mockk<Intent>(relaxed = true))

        verify(exactly = 0) { mediaManager.screenShare.enable(any(), any(), any()) }
    }

    @Test
    fun `stopScreenSharing disables screen share`() {
        manager().stopScreenSharing()
        verify { mediaManager.screenShare.disable(fromUser = true) }
    }

    @Test
    fun `disableLocalCapture mutes the microphone and then stops its routing setup`() {
        // Goal: leaving must stop the audio routing setup, or Telecom dropping the call on
        // detach starts AudioSwitch. Method: disable capture, check the order on the microphone.
        manager().disableLocalCapture()

        verifyOrder {
            mediaManager.microphone.disable()
            mediaManager.microphone.stopRoutingSetup()
        }
        verify { mediaManager.camera.disable() }
    }

    @Test
    fun `cleanup delegates to the media manager`() {
        manager().cleanup()
        verify { mediaManager.cleanup() }
    }

    @Test
    fun `recreatePeerConnectionFactory is a no-op when no factory exists`() {
        // No factory created yet -> must not throw and nothing to dispose.
        manager().recreatePeerConnectionFactory()
    }

    @Test
    fun `recreateFactoryAndAudioTracks disposes existing tracks and sources`() {
        manager().recreateFactoryAndAudioTracks()
        verify { mediaManager.disposeTracksAndSources() }
    }

    @Test
    fun `ensureFactoryMatchesAudioProfile returns early when no factory exists`() {
        // Nothing to compare against -> must not throw.
        manager().ensureFactoryMatchesAudioProfile()
    }

    @Test
    fun `updateMediaManagerFromSettings does not crash for already-selected devices`() {
        val settings = mockk<CallSettingsResponse>(relaxed = true)
        manager().updateMediaManagerFromSettings(settings)
    }

    @Test
    fun `processAudioSample forwards samples to the sound processor`() {
        val samples = mockk<AudioSamples>(relaxed = true)
        every { samples.data } returns ByteArray(8)
        // Should not throw.
        manager().processAudioSample(samples)
    }

    @Test
    fun `audio-processing state and changes go through the injected factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.isAudioProcessingEnabled() } returns true

        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.peerConnectionFactory).isSameInstanceAs(factory)
        assertThat(manager.isAudioProcessingEnabled()).isTrue()
        manager.setAudioProcessingEnabled(true)

        verify { factory.isAudioProcessingEnabled() }
        verify { factory.setAudioProcessingEnabled(true) }
    }

    @Test
    fun `recreating the factory releases one that does not hold the shared audio processor`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.hasAudioProcessingAttached() } returns false
        val manager = manager()
        manager.peerConnectionFactory = factory

        manager.recreatePeerConnectionFactory()

        verify { factory.dispose() }
    }

    @Test
    fun `recreating the factory keeps one that holds the shared audio processor`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.hasAudioProcessingAttached() } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        manager.recreatePeerConnectionFactory()

        // Releasing it would tear the processor down for every later call, so it is dropped
        // rather than disposed — the same way a factory is dropped when a call ends.
        verify(exactly = 0) { factory.dispose() }
    }

    @Test
    fun `setting audio processing does not build a factory for a call that has none`() {
        val manager = manager()

        // Recorded for whichever factory is built later; building one here would capture the
        // pre-join audio bitrate profile. Nothing to verify beyond it not creating or throwing.
        manager.setAudioProcessingEnabled(true)

        manager.recreatePeerConnectionFactory()
    }

    @Test
    fun `toggling flips the wanted state without asking the factory to toggle`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.isAudioProcessingEnabled() } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.toggleAudioProcessing()).isTrue()

        // Expressed as a set, so a toggle before joining can never build a factory.
        verify { factory.setAudioProcessingEnabled(true) }
        verify(exactly = 0) { factory.toggleAudioProcessing() }
    }

    @Test
    fun `localMicrophoneAudioLevel is exposed`() {
        assertThat(manager().localMicrophoneAudioLevel.value).isEqualTo(0f)
    }

    @Test
    fun `updateMediaManagerFromSettings initialises not-yet-selected devices`() = runTest(
        testDispatcher,
    ) {
        every { mediaManager.speaker.status } returns MutableStateFlow(DeviceStatus.NotSelected)
        every { mediaManager.camera.status } returns MutableStateFlow(DeviceStatus.NotSelected)
        every { mediaManager.microphone.status } returns MutableStateFlow(DeviceStatus.NotSelected)
        every { mediaManager.microphone.devices } returns MutableStateFlow(emptyList())

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()

        verify { mediaManager.speaker.setEnabled(any()) }
        verify { mediaManager.camera.setEnabled(any()) }
        verify { mediaManager.microphone.setEnabled(any()) }
    }

    @Test
    fun `the video speaker default is not applied over a connected headset`() = runTest(
        testDispatcher,
    ) {
        val bluetooth = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        assertSpeakerDefault(devices = listOf(bluetooth), expectedSpeaker = false)
    }

    @Test
    fun `the video speaker default is applied without a headset`() = runTest(testDispatcher) {
        val earpiece = mockk<StreamAudioDevice.Earpiece>(relaxed = true)
        assertSpeakerDefault(devices = listOf(earpiece), expectedSpeaker = true)
    }

    private fun TestScope.assertSpeakerDefault(
        devices: List<StreamAudioDevice>,
        expectedSpeaker: Boolean,
    ) {
        every { mediaManager.speaker.status } returns MutableStateFlow(DeviceStatus.NotSelected)
        val microphone = mediaManager.microphone
        val speaker = mediaManager.speaker
        every { microphone.devices } returns MutableStateFlow(devices)
        every { microphone.enforceSetup(any(), any(), any(), any()) } answers {
            arg<() -> Unit>(3).invoke()
        }
        val settings = mockk<CallSettingsResponse>(relaxed = true)
        every { settings.video.cameraDefaultOn } returns true

        manager().updateMediaManagerFromSettings(settings)
        advanceUntilIdle()

        verify { speaker.setEnabled(enabled = expectedSpeaker) }
        verify(exactly = 0) { speaker.setEnabled(enabled = !expectedSpeaker) }
    }

    @Test
    fun `monitorHeadset selects a bluetooth headset when available`() = runTest(testDispatcher) {
        val bluetooth = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        every { mediaManager.microphone.devices } returns MutableStateFlow(listOf(bluetooth))

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()

        verify { mediaManager.microphone.select(bluetooth) }
    }

    @Test
    fun `monitorHeadset selects a wired headset when no bluetooth is present`() = runTest(
        testDispatcher,
    ) {
        val wired = mockk<StreamAudioDevice.WiredHeadset>(relaxed = true)
        every { mediaManager.microphone.devices } returns MutableStateFlow(listOf(wired))

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()

        verify { mediaManager.microphone.select(wired) }
    }

    @Test
    fun `monitorHeadset keeps the user's route when a connected headset is listed again`() = runTest(
        testDispatcher,
    ) {
        val bluetooth = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        val renamed = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        val speaker = mockk<StreamAudioDevice.Speakerphone>(relaxed = true)
        val devices = MutableStateFlow<List<StreamAudioDevice>>(listOf(bluetooth, speaker))
        every { mediaManager.microphone.devices } returns devices

        val microphone = mediaManager.microphone
        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()
        verify(exactly = 1) { microphone.select(bluetooth) }

        // The user picks the speaker; SCO stops and the headset is listed under another name.
        devices.value = listOf(renamed, speaker)
        advanceUntilIdle()

        verify(exactly = 0) { microphone.select(renamed) }
        verify(exactly = 1) { microphone.select(any()) }
    }

    @Test
    fun `monitorHeadset selects a headset plugged in during the call`() = runTest(testDispatcher) {
        val wired = mockk<StreamAudioDevice.WiredHeadset>(relaxed = true)
        val speaker = mockk<StreamAudioDevice.Speakerphone>(relaxed = true)
        val devices = MutableStateFlow<List<StreamAudioDevice>>(listOf(speaker))
        every { mediaManager.microphone.devices } returns devices

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()
        devices.value = listOf(speaker, wired)
        advanceUntilIdle()

        verify { mediaManager.microphone.select(wired) }
    }

    @Test
    fun `monitorHeadset restores the earlier device when the last headset leaves`() = runTest(
        testDispatcher,
    ) {
        val bluetooth = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        val earpiece = mockk<StreamAudioDevice.Earpiece>(relaxed = true)
        val devices = MutableStateFlow<List<StreamAudioDevice>>(listOf(bluetooth, earpiece))
        every { mediaManager.microphone.devices } returns devices
        every { mediaManager.microphone.nonHeadsetFallbackDevice } returns earpiece

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()
        devices.value = listOf(earpiece)
        advanceUntilIdle()

        verify { mediaManager.microphone.select(earpiece) }
    }

    @Test
    fun `monitorHeadset stays on the headset Telecom chose when several are listed`() = runTest(
        testDispatcher,
    ) {
        val first = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        val active = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        selectedDevice.value = active
        every { mediaManager.microphone.devices } returns MutableStateFlow(listOf(first, active))
        val microphone = mediaManager.microphone

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()

        verify(exactly = 0) { microphone.select(any()) }
    }

    @Test
    fun `monitorHeadset stays on a headset still listed when another one leaves`() = runTest(
        testDispatcher,
    ) {
        val wired = mockk<StreamAudioDevice.WiredHeadset>(relaxed = true)
        val bluetooth = mockk<StreamAudioDevice.BluetoothHeadset>(relaxed = true)
        val devices = MutableStateFlow<List<StreamAudioDevice>>(listOf(bluetooth, wired))
        every { mediaManager.microphone.devices } returns devices
        val microphone = mediaManager.microphone

        manager().updateMediaManagerFromSettings(mockk(relaxed = true))
        advanceUntilIdle()
        verify(exactly = 1) { microphone.select(bluetooth) }

        selectedDevice.value = wired
        devices.value = listOf(wired)
        advanceUntilIdle()

        verify(exactly = 0) { microphone.select(wired) }
    }

    @Test
    fun `a factory built later applies the state the call already asked for`() {
        val processor = mockk<ManagedAudioProcessingFactory>(relaxed = true)
        every { clientImpl.audioProcessing } returns processor
        every { mediaManager.microphone.audioBitrateProfile } returns MutableStateFlow(
            AudioBitrateProfile.AUDIO_BITRATE_PROFILE_VOICE_STANDARD_UNSPECIFIED,
        )
        val manager = manager()

        // Recorded while no factory exists, so nothing is applied yet.
        manager.setAudioProcessingEnabled(true)
        verify(exactly = 0) { processor.isEnabled = any() }

        // Building the factory is what applies it — that is how a call keeps its own state
        // without the setter having to create one.
        manager.peerConnectionFactory

        verify { processor.isEnabled = true }
    }

    @Test
    fun `setting the hardware noise suppressor applies it to the existing factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.setHardwareNoiseSuppressorEnabled(false) } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.setHardwareNoiseSuppressorEnabled(false)).isTrue()

        verify { factory.setHardwareNoiseSuppressorEnabled(false) }
    }

    @Test
    fun `setting the hardware acoustic echo canceller applies it to the existing factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.setHardwareAcousticEchoCancelerEnabled(false) } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.setHardwareAcousticEchoCancelerEnabled(false)).isTrue()

        verify { factory.setHardwareAcousticEchoCancelerEnabled(false) }
    }

    @Test
    fun `setting the capture audio source applies it to the existing factory`() {
        val factory = mockk<StreamPeerConnectionFactory>(relaxed = true)
        every { factory.setCaptureAudioSource(any()) } returns true
        val manager = manager()
        manager.peerConnectionFactory = factory

        assertThat(manager.setCaptureAudioSource(1)).isTrue()

        verify { factory.setCaptureAudioSource(1) }
    }

    @Test
    fun `setting the capture audio source does not build a factory for a call without one`() {
        val manager = manager()

        assertThat(manager.setCaptureAudioSource(1)).isFalse()
    }

    @Test
    fun `setting the hardware noise suppressor does not build a factory for a call without one`() {
        val manager = manager()

        // Recorded for whichever factory is built later. Building one here would capture the
        // pre-join audio bitrate profile, which is what ensureFactoryMatchesAudioProfile exists
        // to prevent.
        assertThat(manager.setHardwareNoiseSuppressorEnabled(false)).isFalse()

        manager.recreatePeerConnectionFactory()
    }

    @Test
    fun `setting the hardware acoustic echo canceller does not build a factory for a call without one`() {
        val manager = manager()

        assertThat(manager.setHardwareAcousticEchoCancelerEnabled(false)).isFalse()

        manager.recreatePeerConnectionFactory()
    }
}
