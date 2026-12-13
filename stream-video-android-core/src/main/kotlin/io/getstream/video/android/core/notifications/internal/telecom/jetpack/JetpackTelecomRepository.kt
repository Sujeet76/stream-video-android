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

import android.Manifest
import android.net.Uri
import android.os.Build
import android.telecom.DisconnectCause
import android.telecom.VideoProfile
import androidx.annotation.RequiresApi
import androidx.annotation.RequiresPermission
import androidx.core.telecom.CallAttributesCompat
import androidx.core.telecom.CallControlResult
import androidx.core.telecom.CallControlScope
import androidx.core.telecom.CallsManager
import io.getstream.log.taggedLogger
import io.getstream.video.android.core.notifications.internal.telecom.IncomingCallTelecomAction
import io.getstream.video.android.model.StreamCallId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal class JetpackTelecomRepository(
    private val callsManager: CallsManager,
    private val callId: StreamCallId,
    private val incomingCallTelecomAction: IncomingCallTelecomAction,
) {
    private val logger by taggedLogger("JetpackTelecomRepository")

    // Keeps track of the current TelecomCall state
    private val _currentCall: MutableStateFlow<TelecomCall> = MutableStateFlow(TelecomCall.None)
    val currentCall = _currentCall.asStateFlow()

    private val registrationLock = Any()

    /** Registrations marked pending or running in [registerCall]. Guarded by [registrationLock]. */
    private var registrationCount = 0

    /**
     * How many of [registrationCount] are marks no [registerCall] has picked up yet. Guarded by
     * [registrationLock].
     */
    private var registrationMarkCount = 0

    private val _registering = MutableStateFlow(false)

    /**
     * True from [markRegistrationPending] (or the start of [registerCall]) until that
     * [registerCall] is over: while the registration is in flight, while the call is
     * [TelecomCall.Registered], and through a failed registration's `onException`, which can
     * start another registration. So [currentCall] is `None` with this false only for a call
     * Telecom does not have and is not about to get: audio setup reads the pair to tell a
     * registration still to land from one that failed or ended (MicrophoneManager.setup).
     *
     * Counted, not a flag: a retry started from `onException` overlaps the registration that
     * failed, and the first one ending must not clear the second one's state.
     */
    val registering: StateFlow<Boolean> = _registering.asStateFlow()

    /**
     * Marks a registration about to start, before the coroutine that runs [registerCall] is
     * dispatched, so audio setup in that gap waits for it instead of starting AudioSwitch. Call
     * it once for each [registerCall] that follows, before the call can see this repository.
     */
    fun markRegistrationPending() {
        synchronized(registrationLock) {
            registrationMarkCount++
            registrationCount++
            _registering.value = true
        }
    }

    /** A [registerCall] starts: it takes over a mark made for it, or counts itself. */
    private fun claimRegistration() {
        synchronized(registrationLock) {
            if (registrationMarkCount > 0) {
                registrationMarkCount--
            } else {
                registrationCount++
            }
            check(registrationCount > registrationMarkCount) { "The claim is not counted" }
            _registering.value = true
        }
    }

    /**
     * Gives back a mark whose [registerCall] never ran: its coroutine was cancelled before it was
     * dispatched (the call's scope ended first). Without this the mark would keep [registering]
     * true for the repository's whole life. Marks are interchangeable, so if no mark is left a
     * [registerCall] that came without one has already taken it over and will release it.
     */
    fun releaseUnclaimedMark() {
        synchronized(registrationLock) {
            check(registrationCount >= registrationMarkCount) { "More marks than registrations" }
            if (registrationMarkCount > 0) {
                registrationMarkCount--
                registrationCount--
                _registering.value = registrationCount > 0
            }
        }
    }

    /** A [registerCall] is over. */
    private fun releaseRegistration() {
        synchronized(registrationLock) {
            check(registrationCount > registrationMarkCount) { "Released more than was claimed" }
            registrationCount--
            _registering.value = registrationCount > 0
        }
    }

    /**
     * Register a new call with the provided attributes.
     * Use the [currentCall] StateFlow to receive status updates and process call related actions.
     */
    @RequiresPermission(Manifest.permission.MANAGE_OWN_CALLS)
    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun registerCall(
        displayName: String,
        address: Uri,
        isIncoming: Boolean,
        isVideoCall: Boolean,
    ) = registerCall(
        displayName,
        address,
        isIncoming,
        isVideoCall,
        onRegistered = {},
        onException = {},
    )

    @RequiresPermission(Manifest.permission.MANAGE_OWN_CALLS)
    @RequiresApi(Build.VERSION_CODES.O)
    suspend fun registerCall(
        displayName: String,
        address: Uri,
        isIncoming: Boolean,
        isVideoCall: Boolean,
        onRegistered: () -> Unit,
        onException: (Exception) -> Unit,
    ) {
        logger.d { "[registerCall]" }
        claimRegistration()
        try {
            val failure =
                addCallToTelecom(displayName, address, isIncoming, isVideoCall, onRegistered)
            if (failure != null) {
                logger.e(failure) { "[registerCall] exception: ${failure.message}" }
                // After the failed call's state is cleared, and still counted as registering: a
                // registration started from here is not undone by this one ending.
                onException(failure)
            }
        } finally {
            releaseRegistration()
        }
    }

    /**
     * Adds the call to Telecom and suspends while Telecom has it. Returns the failure when Telecom
     * refused it, null when the call ran and ended (or another call is registered).
     */
    @RequiresPermission(Manifest.permission.MANAGE_OWN_CALLS)
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun addCallToTelecom(
        displayName: String,
        address: Uri,
        isIncoming: Boolean,
        isVideoCall: Boolean,
        onRegistered: () -> Unit,
    ): Exception? {
        // For simplicity we don't support multiple calls
        if (_currentCall.value is TelecomCall.Registered) {
            logger.e { "[registerCall] There cannot be more than one call at the same time." }
            return null
        }

        // Create the call attributes
        val attributes = CallAttributesCompat(
            displayName = displayName,
            address = address,
            direction = if (isIncoming) {
                CallAttributesCompat.DIRECTION_INCOMING
            } else {
                CallAttributesCompat.DIRECTION_OUTGOING
            },
            callType = if (isVideoCall) {
                CallAttributesCompat.CALL_TYPE_VIDEO_CALL
            } else {
                CallAttributesCompat.CALL_TYPE_AUDIO_CALL
            },
            callCapabilities = (
                CallAttributesCompat.SUPPORTS_SET_INACTIVE
                    or CallAttributesCompat.SUPPORTS_STREAM
                    or CallAttributesCompat.SUPPORTS_TRANSFER
                ),
        )

        // Creates a channel to send actions to the call scope.
        val actionSource = Channel<TelecomCallAction>(
            capacity = Channel.BUFFERED,
        )
        // Register the call and handle actions in the scope
        try {
            logger.d { "[registerCall] addCall" }
            callsManager.addCall(
                attributes,
                onIsCallAnswered, // Watch needs to know if it can answer the call
                onIsCallDisconnected,
                onIsCallActive,
                onIsCallInactive,
            ) {
                // Consume the actions to interact with the call inside the scope
                launch {
                    processCallActions(actionSource.consumeAsFlow())
                }

                // Update the state to registered with default values while waiting for Telecom updates
                _currentCall.value = TelecomCall.Registered(
                    id = getCallId(),
                    isActive = false,
                    isOnHold = false,
                    callAttributes = attributes,
                    isMuted = false,
                    errorCode = null,
                    currentCallEndpoint = null,
                    availableCallEndpoints = emptyList(),
                    actionSource = actionSource,
                )
                logger.d { "[registerCall] _currentCall set to Registered" }
                onRegistered()
                launch {
                    currentCallEndpoint.collect {
                        updateCurrentCall {
                            copy(currentCallEndpoint = it)
                        }
                    }
                }
                launch {
                    availableEndpoints.collect {
                        updateCurrentCall {
                            copy(availableCallEndpoints = it)
                        }
                    }
                }
                launch {
                    isMuted.collect {
                        updateCurrentCall {
                            copy(isMuted = it)
                        }
                    }
                }
            }
            return null
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            return ex
        } finally {
            logger.d { "[registerCall] finally" }
            _currentCall.value = TelecomCall.None
        }
    }

    /**
     * Collect the action source to handle client actions inside the call scope
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun CallControlScope.processCallActions(actionSource: Flow<TelecomCallAction>) {
        actionSource.collect { action ->
            logger.d { "[processCallActions]: action: $action" }
            when (action) {
                is TelecomCallAction.Answer -> {
                    doAnswer(action.isAudioCall)
                }

                is TelecomCallAction.Disconnect -> {
                    doDisconnect(action)
                }

                is TelecomCallAction.SwitchAudioEndpoint -> {
                    doSwitchEndpoint(action)
                }

                is TelecomCallAction.TransferCall -> {
                    val call = _currentCall.value as? TelecomCall.Registered
                    val endpoints = call?.availableCallEndpoints?.firstOrNull {
                        it.identifier == action.endpointId
                    }
                    requestEndpointChange(
                        endpoint = endpoints ?: return@collect,
                    )
                }

                TelecomCallAction.Hold -> {
                    when (val result = setInactive()) {
                        is CallControlResult.Success -> {
                            onIsCallInactive()
                        }

                        is CallControlResult.Error -> {
                            updateCurrentCall {
                                copy(errorCode = result.errorCode)
                            }
                        }
                    }
                }

                TelecomCallAction.Activate -> {
                    when (val result = setActive()) {
                        is CallControlResult.Success -> {
                            logger.d { "[processCallActions] CallControlResult.Success" }
                            onIsCallActive()
                        }

                        is CallControlResult.Error -> {
                            logger.d { "[processCallActions] CallControlResult.Error errorCode: ${result.errorCode}" }
                            updateCurrentCall {
                                copy(errorCode = result.errorCode)
                            }
                        }
                    }
                }

                is TelecomCallAction.ToggleMute -> {
                    // We cannot programmatically mute the telecom stack. Instead we just update
                    // the state of the call and this will start/stop audio capturing.
                    updateCurrentCall {
                        copy(isMuted = !isMuted)
                    }
                }
            }
        }
    }

    /**
     * Update the current state of our call applying the transform lambda only if the call is
     * registered. Otherwise keep the current state
     */
    private fun updateCurrentCall(transform: TelecomCall.Registered.() -> TelecomCall) {
        _currentCall.update { call ->
            if (call is TelecomCall.Registered) {
                call.transform()
            } else {
                call
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun CallControlScope.doSwitchEndpoint(
        action: TelecomCallAction.SwitchAudioEndpoint,
    ) {
        logger.d { "[doSwitchEndpoint], action: $action" }
        // TODO once availableCallEndpoints is a state flow we can just get the value
        val endpoints = (_currentCall.value as TelecomCall.Registered).availableCallEndpoints

        // Switch to the given endpoint or fallback to the best possible one.
        val newEndpoint = endpoints.firstOrNull { it.identifier == action.endpointId }

        if (newEndpoint != null) {
            requestEndpointChange(newEndpoint).also {
                when (it) {
                    is CallControlResult.Success -> {
                        logger.d { "[doSwitchEndpoint] Endpoint ${newEndpoint.name} changed successfully: $it " }
                    }
                    is CallControlResult.Error -> {
                        logger.w { "[doSwitchEndpoint] Endpoint ${newEndpoint.name} changed with error: $it " }
                    }
                }
            }
        }
    }

    private suspend fun CallControlScope.doDisconnect(action: TelecomCallAction.Disconnect) {
        logger.d { "[doDisconnect] action: $action " }
        disconnect(action.cause)
        updateCurrentCall {
            TelecomCall.Unregistered(id, callAttributes, action.cause)
        }
    }

    private suspend fun CallControlScope.doAnswer(isAudioCall: Boolean) {
        val callType = if (isAudioCall) {
            CallAttributesCompat.CALL_TYPE_AUDIO_CALL
        } else {
            CallAttributesCompat.CALL_TYPE_VIDEO_CALL
        }
        val result = answer(answerArgument(callType, Build.VERSION.SDK_INT))

        when (result) {
            is CallControlResult.Success -> {
                onIsCallAnswered(callType)
            }

            is CallControlResult.Error -> {
                logger.w { "[CallControlScope.doAnswer] error with ${result.errorCode}" }
                updateCurrentCall {
                    TelecomCall.Unregistered(
                        id = id,
                        callAttributes = callAttributes,
                        disconnectCause = DisconnectCause(DisconnectCause.BUSY),
                    )
                }
            }
        }
    }

    /**
     *  Can the call be successfully answered??
     *  TIP: We would check the connection/call state to see if we can answer a call
     *  Example you may need to wait for another call to hold.
     **/
    val onIsCallAnswered: suspend(type: Int) -> Unit = {
        logger.d { "[onIsCallAnswered]" }
        updateCurrentCall {
            copy(isActive = true, isOnHold = false)
        }
        incomingCallTelecomAction.onAnswer(callId)
    }

    /**
     * Can the call perform a disconnect
     */
    private val onIsCallDisconnected: suspend (cause: DisconnectCause) -> Unit = { cause ->
        logger.d { "[onIsCallDisconnected] with cause $cause" }
        updateCurrentCall {
            TelecomCall.Unregistered(id, callAttributes, cause)
        }
        incomingCallTelecomAction.onDisconnect(callId)
    }

    /**
     *  Check is see if we can make the call active.
     *  Other calls and state might stop us from activating the call
     */
    val onIsCallActive: suspend () -> Unit = {
        logger.d { "[onIsCallActive]" }
        updateCurrentCall {
            copy(
                errorCode = null,
                isActive = true,
                isOnHold = false,
            )
        }
    }

    /**
     * Check to see if we can make the call inactivate
     */
    val onIsCallInactive: suspend () -> Unit = {
        logger.d { "[onIsCallInactive]" }
        updateCurrentCall {
            copy(
                errorCode = null,
                isOnHold = true,
            )
        }
    }

    internal companion object {
        /**
         * What [CallControlScope.answer] is given for [callType]. From Android 14 core-telecom
         * hands it to the platform's CallControl, which takes the call type. Below that,
         * core-telecom 1.0.1 sets it on the Connection as the video state as it is, where
         * CALL_TYPE_AUDIO_CALL (1) reads as VideoProfile.STATE_TX_ENABLED: Telecom then treats a
         * voice call as a video call and moves its route to the speaker. There it gets the video
         * state the call type means.
         */
        fun answerArgument(callType: Int, sdkInt: Int): Int = when {
            sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE -> callType
            callType == CallAttributesCompat.CALL_TYPE_VIDEO_CALL -> VideoProfile.STATE_BIDIRECTIONAL
            else -> VideoProfile.STATE_AUDIO_ONLY
        }
    }
}

/**
 * Launches the [registerCall][JetpackTelecomRepository.registerCall] that a
 * [markRegistrationPending][JetpackTelecomRepository.markRegistrationPending] was made for. If
 * the coroutine is cancelled before it runs (the scope ended between the mark and the dispatch),
 * the mark is released, so [registering][JetpackTelecomRepository.registering] does not stay true.
 * [register] must call `registerCall` first: it claims the mark before its first suspension.
 *
 * Not `CoroutineStart.ATOMIC`: it is experimental in kotlinx.coroutines 1.9.
 */
internal fun CoroutineScope.launchMarkedRegistration(
    repository: JetpackTelecomRepository,
    context: CoroutineContext = EmptyCoroutineContext,
    register: suspend () -> Unit,
): Job {
    val started = AtomicBoolean(false)
    val job = launch(context) {
        started.set(true)
        register()
    }
    job.invokeOnCompletion {
        if (!started.get()) {
            repository.releaseUnclaimedMark()
        }
    }
    return job
}
