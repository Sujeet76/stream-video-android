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
import android.telecom.DisconnectCause
import androidx.core.telecom.CallAttributesCompat
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.InteractionSource
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCall
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomCallAction

/**
 * Valid disconnected cause: [DisconnectCause.LOCAL, DisconnectCause.REMOTE, DisconnectCause.MISSED, or DisconnectCause.REJECTED]
 */
class TelecomCallController(val context: Context) {
    private val logger by taggedLogger("TelecomCallController")
    private val telecomPermissions = TelecomPermissions()
    private val telecomHelper = TelecomHelper()

    fun leaveCall(call: Call) {
        // Whatever the registration's state: one still waiting for Telecom to create the call is
        // disconnected once it exists, and a registered one even if the call's scope is cancelled
        // before the Disconnect action below is carried out (core-telecom leaks both otherwise).
        call.state.jetpackTelecomRepository?.end()
        performAction(call) {
            if (it is TelecomCall.Registered) {
                it.processAction(
                    TelecomCallAction.Disconnect(
                        DisconnectCause(
                            DisconnectCause.LOCAL,
                        ),
                        InteractionSource.PHONE,
                    ),
                )
            }
        }
    }

    fun onAnswer(call: Call) {
        performAction(call) {
            if (it is TelecomCall.Registered) {
                // Answered as the type it was registered as. Answering every call the user may
                // send video on (SendVideo) as video made Telecom treat voice calls as video
                // calls, whose route falls back to the speaker.
                val isAudioCall = it.callAttributes.callType == CallAttributesCompat.CALL_TYPE_AUDIO_CALL
                it.processAction(TelecomCallAction.Answer(isAudioCall))
            }
        }
    }

    private fun performAction(call: Call, block: (TelecomCall) -> Unit) {
        val callConfig = (call.client as StreamVideoClient).callServiceConfigRegistry.get(call.type)
        if (telecomPermissions.canUseTelecom(callConfig, context)) {
            if (telecomHelper.canUseJetpackTelecom()) {
                val telecomCall =
                    call.state.jetpackTelecomRepository?.currentCall?.value
                if (telecomCall == null) {
                    logger.w { "[performAction] unable to perform action as currentCall is null" }
                }
                telecomCall?.let {
                    block(telecomCall)
                }
            }
        }
    }
}
