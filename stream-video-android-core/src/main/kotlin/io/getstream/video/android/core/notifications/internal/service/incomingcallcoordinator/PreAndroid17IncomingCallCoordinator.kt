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

package io.getstream.video.android.core.notifications.internal.service.incomingcallcoordinator

import android.annotation.SuppressLint
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.Call
import io.getstream.video.android.core.IncomingRingtoneOwner
import io.getstream.video.android.core.StreamVideoClient
import io.getstream.video.android.core.notifications.NotificationType
import io.getstream.video.android.core.notifications.internal.VideoPushDelegate.Companion.DEFAULT_CALL_TEXT
import io.getstream.video.android.core.notifications.internal.service.CallService.Companion.TRIGGER_REMOVE_INCOMING_CALL
import io.getstream.video.android.core.notifications.internal.service.CallServiceConfig
import io.getstream.video.android.core.notifications.internal.service.IncomingCallPresenter
import io.getstream.video.android.core.notifications.internal.service.IncomingCallRequest
import io.getstream.video.android.core.notifications.internal.service.JetpackTelecomRepositoryProvider
import io.getstream.video.android.core.notifications.internal.service.ServiceIntentBuilder
import io.getstream.video.android.core.notifications.internal.service.ShowIncomingCallResult
import io.getstream.video.android.core.notifications.internal.service.StartServiceParam
import io.getstream.video.android.core.notifications.internal.service.models.ServiceRoute
import io.getstream.video.android.core.notifications.internal.telecom.TelecomHelper
import io.getstream.video.android.core.notifications.internal.telecom.TelecomPermissions
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.launchMarkedRegistration
import io.getstream.video.android.core.notifications.internal.telecom.telecomAddress
import io.getstream.video.android.core.utils.safeCallWithResult
import io.getstream.video.android.model.StreamCallId

/** Coordinates the legacy incoming-call flow, where CallService owns the ringtone. */
internal class PreAndroid17IncomingCallCoordinator(
    private val context: Context,
    private val client: StreamVideoClient,
    private val incomingCallPresenter: IncomingCallPresenter,
    private val serviceIntentBuilder: ServiceIntentBuilder,
    private val telecomPermissions: TelecomPermissions,
    private val telecomHelper: TelecomHelper,
    private val jetpackTelecomRepositoryProvider: JetpackTelecomRepositoryProvider,
) : IncomingCallCoordinator {

    private val logger by taggedLogger("PreAndroid17IncomingCallCoordinator")

    @SuppressLint("MissingPermission", "NewApi")
    override fun showIncomingCall(request: IncomingCallRequest) {
        val call = client.call(request.callId.type, request.callId.id)
        call.state.updateServiceRoute(ServiceRoute.LEGACY_CALL_SERVICE)
        call.state.updateIncomingRingtoneOwner(IncomingRingtoneOwner.Legacy)
        val notification = request.notificationProvider()
        val result = incomingCallPresenter.showIncomingCall(
            context = context,
            callId = request.callId,
            callDisplayName = request.callDisplayName,
            callServiceConfiguration = request.callServiceConfiguration,
            notification = notification,
        )
        logger.d { "[showIncomingCall] service start result: $result" }

        if (result != ShowIncomingCallResult.FG_SERVICE ||
            !telecomPermissions.canUseTelecom(request.callServiceConfiguration, context) ||
            !telecomHelper.canUseJetpackTelecom()
        ) {
            return
        }

        updateIncomingCallNotification(request, notification)
        val jetpackTelecomRepository = call.state.jetpackTelecomRepository
            ?: jetpackTelecomRepositoryProvider.get(request.callId)
        // Pending before the call can see the repository: audio setup reading it in between
        // would take the call for unregistered and start AudioSwitch.
        jetpackTelecomRepository.markRegistrationPending()
        call.state.jetpackTelecomRepository = jetpackTelecomRepository
        val addressUri = telecomAddress(client.telecomConfig?.schema)
        val formattedCallDisplayName = request.callDisplayName
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_CALL_TEXT
        logger.i {
            "[showIncomingCall] registering ${call.cid} with Telecom " +
                "(call@${System.identityHashCode(call)})"
        }
        call.scope.launchMarkedRegistration(jetpackTelecomRepository) {
            jetpackTelecomRepository.registerCall(
                displayName = formattedCallDisplayName,
                address = addressUri,
                isIncoming = true,
                isVideoCall = request.isVideo,
            )
        }
    }

    override fun finishIncomingCall(call: Call) = Unit

    override fun dismissIncomingCall(
        callId: StreamCallId,
        config: CallServiceConfig,
    ) {
        safeCallWithResult {
            context.startService(
                serviceIntentBuilder.buildStartIntent(
                    context,
                    StartServiceParam(
                        callId = callId,
                        trigger = TRIGGER_REMOVE_INCOMING_CALL,
                        callServiceConfiguration = config,
                    ),
                ),
            )!!
        }.onError {
            val notificationId = callId.getNotificationId(NotificationType.Incoming)
            logger.d { "[dismissIncomingCall] notificationId: $notificationId" }
            NotificationManagerCompat.from(context).cancel(notificationId)
        }
    }

    private fun updateIncomingCallNotification(
        request: IncomingCallRequest,
        notification: android.app.Notification?,
    ) {
        notification?.let {
            val notificationId = request.callId.getNotificationId(NotificationType.Incoming)
            client.call(request.callId.type, request.callId.id)
                .state.updateNotification(notificationId, notification)
        }
    }
}
