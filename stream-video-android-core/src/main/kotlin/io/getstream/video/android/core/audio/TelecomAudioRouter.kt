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

import androidx.core.telecom.CallEndpointCompat
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Audio routing for a call registered with Telecom, with Telecom as its only source.
 *
 * Telecom owns the route of a registered call: it moves it itself (a headset connects, its
 * link drops) and overrides what the app sets on AudioManager. Running AudioSwitch beside it
 * gave two owners. Both reacted to the same route change, and AudioSwitch's Bluetooth
 * handling (SCO start/stop retries, AudioManager reads) runs on the main thread, where each
 * AudioManager call waits on the audio service while Telecom is moving the route: the UI
 * stalled for up to a second after a route pick.
 *
 * Here nothing touches AudioManager. The devices are Telecom's endpoints, so each Bluetooth
 * headset is listed by its own name. The selected device is Telecom's current endpoint, and a
 * pick asks Telecom for that exact endpoint. A pick shows at once; when Telecom does not move
 * to it within [switchTimeout], the selection goes back to Telecom's route.
 *
 * [onRoutes] gets the devices and the selected device on every change, from one coroutine
 * on [scope].
 */
internal class TelecomAudioRouter(
    private val scope: CoroutineScope,
    private val telecomCall: StateFlow<TelecomCall>,
    private val onRoutes: (devices: List<StreamAudioDevice>, selected: StreamAudioDevice?) -> Unit,
    private val switchTimeout: Duration = SWITCH_TIMEOUT,
) {
    private val logger by taggedLogger("Audio:TelecomRouter")

    /** A pick; compared by identity, so a later pick of the same device is a new request. */
    private class Request(val device: StreamAudioDevice)

    /** The pick being applied, shown as selected until Telecom moves to it or the switch gives up. */
    private val requested = MutableStateFlow<Request?>(null)

    private val lock = Any()
    private var routesJob: Job? = null
    private var switchJob: Job? = null

    fun start() {
        synchronized(lock) {
            if (routesJob != null) return
            // The only place routes are published from, so a newer state is never overwritten by
            // an older one.
            routesJob = scope.launch {
                combine(telecomCall, requested) { call, request -> call to request }
                    .collect { (call, request) -> publish(call, request) }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            routesJob?.cancel()
            routesJob = null
            switchJob?.cancel()
            switchJob = null
            requested.value = null
        }
    }

    /**
     * Asks Telecom to route the call to [device]. Waits up to [switchTimeout] for the call to be
     * registered with a matching endpoint (a headset that is still connecting).
     */
    fun select(device: StreamAudioDevice) {
        val request = Request(device)
        synchronized(lock) {
            // A switch sent for an earlier pick may still be on its way to Telecom (cancelling the
            // job does not take it back), so Telecom's current endpoint does not tell whether this
            // pick still has to be sent: it is sent anyway.
            val earlierPickPending = switchJob?.isActive == true
            switchJob?.cancel()
            requested.value = request
            switchJob = scope.launch { applySwitch(request, earlierPickPending) }
        }
    }

    private suspend fun applySwitch(request: Request, earlierPickPending: Boolean) {
        val device = request.device
        val call = withTimeoutOrNull(switchTimeout) {
            telecomCall.mapNotNull { call ->
                (call as? TelecomCall.Registered)?.takeIf { it.endpointFor(device) != null }
            }.first()
        }
        if (call == null) {
            logger.w { "[select] Telecom has no endpoint for $device; keeping its route" }
        } else {
            val endpoint = call.endpointFor(device)!!
            if (earlierPickPending || call.currentCallEndpoint?.identifier != endpoint.identifier) {
                logger.i { "[select] Switching Telecom endpoint to '${endpoint.name}' (type=${endpoint.type})" }
                call.processAction(TelecomCallAction.SwitchAudioEndpoint(endpoint.identifier))
                val moved = withTimeoutOrNull(switchTimeout) {
                    telecomCall.first {
                        (it as? TelecomCall.Registered)?.currentCallEndpoint?.identifier ==
                            endpoint.identifier
                    }
                }
                if (moved == null) {
                    logger.w { "[select] Telecom did not move to '${endpoint.name}' within $switchTimeout" }
                }
            }
        }
        requested.compareAndSet(request, null)
    }

    private fun publish(call: TelecomCall, request: Request?) {
        val registered = call as? TelecomCall.Registered
        val devices = registered?.availableCallEndpoints.orEmpty().toStreamAudioDevices()
        val current = registered?.currentCallEndpoint?.toStreamAudioDevice()
        onRoutes(devices, request?.device ?: current)
    }

    internal companion object {
        val SWITCH_TIMEOUT = 2.seconds

        /** Headsets first, as AudioSwitch orders them: the first device that is not the speaker is a headset when one is connected. */
        private val ORDER = listOf(
            CallEndpointCompat.TYPE_BLUETOOTH,
            CallEndpointCompat.TYPE_WIRED_HEADSET,
            CallEndpointCompat.TYPE_EARPIECE,
            CallEndpointCompat.TYPE_SPEAKER,
        )

        fun List<CallEndpointCompat>.toStreamAudioDevices(): List<StreamAudioDevice> =
            sortedBy { ORDER.indexOf(it.type).takeIf { index -> index >= 0 } ?: ORDER.size }
                .mapNotNull { it.toStreamAudioDevice() }
                .distinct()

        /**
         * A Bluetooth headset carries the name Telecom gives it (the device's own); the other
         * kinds keep the names AudioSwitch gave them, so devices an app built for those still
         * match.
         */
        fun CallEndpointCompat.toStreamAudioDevice(): StreamAudioDevice? = when (type) {
            CallEndpointCompat.TYPE_BLUETOOTH -> name.toString().let {
                StreamAudioDevice.BluetoothHeadset(
                    name = it,
                    audio = AudioDevices.bluetoothHeadset(it),
                )
            }
            CallEndpointCompat.TYPE_WIRED_HEADSET ->
                StreamAudioDevice.WiredHeadset(audio = AudioDevices.wiredHeadset())
            CallEndpointCompat.TYPE_EARPIECE -> StreamAudioDevice.Earpiece(
                audio = AudioDevices.earpiece(),
            )
            CallEndpointCompat.TYPE_SPEAKER -> StreamAudioDevice.Speakerphone(
                audio = AudioDevices.speakerphone(),
            )
            else -> null
        }

        /**
         * The endpoint for [device]: the one it was made from, else (a device built by the app,
         * such as a Bluetooth headset without its name) the first of its kind.
         */
        fun TelecomCall.Registered.endpointFor(device: StreamAudioDevice): CallEndpointCompat? =
            availableCallEndpoints.firstOrNull { it.toStreamAudioDevice() == device }
                ?: availableCallEndpoints.firstOrNull { it.type == device.endpointType() }

        private fun StreamAudioDevice.endpointType(): Int = when (this) {
            is StreamAudioDevice.BluetoothHeadset -> CallEndpointCompat.TYPE_BLUETOOTH
            is StreamAudioDevice.WiredHeadset -> CallEndpointCompat.TYPE_WIRED_HEADSET
            is StreamAudioDevice.Earpiece -> CallEndpointCompat.TYPE_EARPIECE
            is StreamAudioDevice.Speakerphone -> CallEndpointCompat.TYPE_SPEAKER
        }
    }
}
