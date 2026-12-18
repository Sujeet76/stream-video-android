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
import android.os.ParcelUuid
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

internal class JetpackTelecomRepository(
    private val callsManager: CallsManager,
    private val callId: StreamCallId,
    private val incomingCallTelecomAction: IncomingCallTelecomAction,
    private val registrations: TelecomRegistrations,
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

    /**
     * How many of [registrationMarkCount] were pending when [end] ran: the [registerCall]s that
     * take them are for a call already left and register nothing. Guarded by [registrationLock].
     */
    private var endedMarkCount = 0

    /**
     * Registrations claimed by a [registerCall] and not over yet, for [end]. Guarded by
     * [registrationLock].
     */
    private val liveRegistrations = ArrayList<Registration>()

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
     * One [registerCall]'s Telecom call. Each has its own ended signal: Android 17's fallback
     * registers again on the same repository, and ending one must not end the other.
     */
    private class Registration {
        /** Completed by [end] (or a cancelled [registerCall]): the call is left. */
        val ended = CompletableDeferred<Unit>()

        /** Completed once the Telecom part of the registration and all its coroutines are over. */
        val done: CompletableJob = Job()

        /** Set by whoever disconnects the Telecom call first, so it is disconnected once. */
        val disconnectClaimed = AtomicBoolean(false)

        /** Telecom's id of the call once it exists: the [currentCall] states this one owns. */
        @Volatile
        var telecomCallId: ParcelUuid? = null

        /**
         * The job running `addCall`, once it runs. Cancelled when Telecom does not answer a
         * disconnect, so the registration does not stay pinned for the process's life.
         */
        @Volatile
        var telecomJob: Job? = null

        /**
         * Whether the Telecom part was launched; it then finishes the registration itself. Read
         * and written only by the [registerCall] coroutine.
         */
        var telecomPartLaunched = false

        val isEnded: Boolean get() = ended.isCompleted
    }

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

    /**
     * A [registerCall] starts: it takes over a mark made for it, or counts itself, and its
     * registration is live for [end] from here, under the same lock, so a leave never falls
     * between the claim and the registration. The registration is ended already when the mark it
     * took was pending when [end] ran: the call was left before this started.
     */
    private fun claimRegistration(): Registration {
        synchronized(registrationLock) {
            val registration = Registration()
            if (registrationMarkCount > 0) {
                registrationMarkCount--
                if (endedMarkCount > 0) {
                    endedMarkCount--
                    registration.ended.complete(Unit)
                }
            } else {
                registrationCount++
            }
            check(registrationCount > registrationMarkCount) { "The claim is not counted" }
            check(endedMarkCount <= registrationMarkCount) { "More ended marks than marks" }
            liveRegistrations.add(registration)
            if (!registration.isEnded) {
                registrations.trackLive(registration, callId.cid) { endRegistration(registration) }
            }
            _registering.value = true
            return registration
        }
    }

    /** [registration] is over: [end] no longer reaches it, and a redial need not wait for it. */
    private fun finishRegistration(registration: Registration) {
        synchronized(registrationLock) {
            val removed = liveRegistrations.remove(registration)
            check(removed) { "A registration finished twice" }
        }
        // False when the leave or endLive took it out already.
        registrations.untrackLive(registration)
        registration.done.complete()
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
                // An ended mark first: a call's scope ends after it is left.
                if (endedMarkCount > 0) endedMarkCount--
                _registering.value = registrationCount > 0
            }
            check(endedMarkCount <= registrationMarkCount) { "More ended marks than marks" }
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
     * The call is left: disconnects it from Telecom whatever the registration's state. A call
     * still waiting for Telecom to create its connection is disconnected as soon as it exists;
     * a registered one at once (on [TelecomRegistrations.endDispatcher]); a [registerCall]
     * marked but not started yet registers nothing. Afterwards Telecom's answer and disconnect
     * callbacks for these calls do nothing, and their failures are not reported.
     *
     * Registrations started after this are not affected: the repository can register again.
     * Safe to call more than once and from any thread.
     */
    fun end() {
        var endedMarks: Int
        val live = synchronized(registrationLock) {
            endedMarkCount = registrationMarkCount
            endedMarks = endedMarkCount
            liveRegistrations.toList()
        }
        logger.i { "[end] live registrations: ${live.size}, pending marks: $endedMarks" }
        live.forEach(::endRegistration)
    }

    private fun endRegistration(registration: Registration) {
        if (registration.ended.complete(Unit)) {
            registrations.trackEnding(registration.done)
        }
        registrations.untrackLive(registration)
        check(registration.isEnded) { "An ended registration is not ended" }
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

    /**
     * Registers the call and suspends while Telecom has it. The Telecom part runs in
     * [TelecomRegistrations.scope], not in the caller's scope (see [TelecomRegistrations] for the
     * core-telecom leak this avoids): cancelling this coroutine ends the registration (as [end]
     * does) and rethrows, and the Telecom part disconnects the call by itself.
     */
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
        val registration = claimRegistration()
        try {
            if (registration.isEnded) {
                logger.i { "[registerCall] the call was left before it started; not registering" }
                return
            }
            val failure = try {
                runRegistration(
                    registration,
                    callAttributes(displayName, address, isIncoming, isVideoCall),
                    onRegistered,
                )
            } catch (ex: CancellationException) {
                // A backstop for a cleanup that cancels the call's scope without leaving.
                endRegistration(registration)
                throw ex
            }
            if (failure == null) return
            if (registration.isEnded) {
                // Android 17's fallback would register a call that was left again.
                logger.i { "[registerCall] failed after it was left: ${failure.message}" }
                return
            }
            logger.e(failure) { "[registerCall] exception: ${failure.message}" }
            // After the failed call's state is cleared, and still counted as registering: a
            // registration started from here is not undone by this one ending.
            onException(failure)
        } finally {
            if (!registration.telecomPartLaunched) finishRegistration(registration)
            releaseRegistration()
        }
    }

    /**
     * Runs [registration]'s Telecom part in [TelecomRegistrations.scope] and waits for it. One job
     * per registration: its children (the action and endpoint collectors, core-telecom's own
     * callback coroutines) are cancelled once `addCall` returns, so none outlives the call.
     */
    @RequiresPermission(Manifest.permission.MANAGE_OWN_CALLS)
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun runRegistration(
        registration: Registration,
        attributes: CallAttributesCompat,
        onRegistered: () -> Unit,
    ): Exception? {
        check(!registration.telecomPartLaunched) { "A registration runs twice" }
        // On the caller's dispatcher, as before: onRegistered posts notifications from there.
        val dispatcher = currentCoroutineContext()[ContinuationInterceptor] ?: EmptyCoroutineContext
        val telecomPart = registrations.scope.async(dispatcher) {
            try {
                registrations.awaitEnding(except = registration.done)
                if (registration.isEnded) {
                    logger.i { "[runRegistration] left before Telecom was asked; not registering" }
                    null
                } else {
                    addCallToTelecom(registration, attributes, onRegistered)
                }
            } finally {
                coroutineContext.job.cancelChildren()
            }
        }
        registration.telecomPartLaunched = true
        telecomPart.invokeOnCompletion { finishRegistration(registration) }
        return try {
            telecomPart.await()
        } catch (ex: CancellationException) {
            // Our own cancellation goes on to registerCall, which ends the registration.
            currentCoroutineContext().ensureActive()
            // Only the Telecom part was cancelled (a disconnect Telecom never answered): over,
            // with nothing to report.
            logger.w { "[runRegistration] the Telecom part was cancelled: ${ex.message}" }
            null
        }
    }

    private fun callAttributes(
        displayName: String,
        address: Uri,
        isIncoming: Boolean,
        isVideoCall: Boolean,
    ) = CallAttributesCompat(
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

    /**
     * Adds the call to Telecom and suspends while Telecom has it. Returns the failure when Telecom
     * refused it, null when the call ran and ended (or another call is registered).
     */
    @RequiresPermission(Manifest.permission.MANAGE_OWN_CALLS)
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun addCallToTelecom(
        registration: Registration,
        attributes: CallAttributesCompat,
        onRegistered: () -> Unit,
    ): Exception? {
        // For simplicity we don't support multiple calls
        if (_currentCall.value is TelecomCall.Registered) {
            logger.e { "[registerCall] There cannot be more than one call at the same time." }
            return null
        }

        // Creates a channel to send actions to the call scope. A full channel refuses the action
        // (processAction uses trySend and reports it), as Channel.BUFFERED did.
        val actionSource = Channel<TelecomCallAction>(
            capacity = ACTION_COUNT_MAX,
            onBufferOverflow = BufferOverflow.SUSPEND,
        )
        val telecomJob = currentCoroutineContext().job
        registration.telecomJob = telecomJob
        // Under the registration's job, so all of it is cancelled once addCall returns, but
        // supervised: a collector that throws must not cancel addCall (the call would leak as
        // in path B) nor the coroutine that disconnects the call once it is left.
        val children = CoroutineScope(
            currentCoroutineContext() +
                SupervisorJob(parent = telecomJob) +
                CoroutineExceptionHandler { _, error ->
                    logger.e(error) { "[registerCall] a call coroutine failed: ${error.message}" }
                },
        )
        // Register the call and handle actions in the scope
        try {
            logger.d { "[registerCall] addCall" }
            callsManager.addCall(
                attributes,
                { callType -> onCallAnswered(registration, callType) },
                { cause -> onCallDisconnected(registration, cause) },
                { onCallActive(registration) },
                { onCallInactive(registration) },
            ) {
                onTelecomCallReady(registration, children, attributes, actionSource, onRegistered)
            }
            return null
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            return ex
        } finally {
            logger.d { "[registerCall] finally" }
            clearOwnCall(registration)
        }
    }

    /**
     * Telecom has the call. The disconnect for an ended registration is armed first, before the
     * call is published, so a call left at any point (before the connection arrived, between
     * here and the publish, or while registered) is disconnected once; nothing decides by
     * checking first whether it has ended.
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private fun CallControlScope.onTelecomCallReady(
        registration: Registration,
        children: CoroutineScope,
        attributes: CallAttributesCompat,
        actionSource: Channel<TelecomCallAction>,
        onRegistered: () -> Unit,
    ) {
        val controlScope = this
        children.launch {
            registration.ended.await()
            logger.i { "[onTelecomCallReady] the call was left; disconnecting it from Telecom" }
            controlScope.disconnectOnce(registration, DisconnectCause(DisconnectCause.LOCAL))
        }
        check(registration.telecomCallId == null) { "Telecom created one registration twice" }
        val telecomCallId = getCallId()
        registration.telecomCallId = telecomCallId
        if (registration.isEnded) {
            logger.i { "[onTelecomCallReady] left while Telecom created the call; not publishing" }
            return
        }
        // Consume the actions to interact with the call inside the scope
        children.launch {
            controlScope.processCallActions(registration, actionSource.consumeAsFlow())
        }

        // Registered with default values while waiting for Telecom updates.
        _currentCall.value = TelecomCall.Registered(
            id = telecomCallId,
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
        if (registration.isEnded) {
            // Left between the check above and here. The call is disconnected all the same; take
            // back the published state. What onRegistered did stays done: the caller's leave
            // undoes it (a microsecond window, not worth a hook into every caller).
            logger.i { "[onTelecomCallReady] left while it was published; taking it back" }
            clearOwnCall(registration)
            return
        }
        children.launch {
            currentCallEndpoint.collect {
                updateOwnCall(registration) { copy(currentCallEndpoint = it) }
            }
        }
        children.launch {
            availableEndpoints.collect {
                updateOwnCall(registration) { copy(availableCallEndpoints = it) }
            }
        }
        children.launch {
            isMuted.collect {
                updateOwnCall(registration) { copy(isMuted = it) }
            }
        }
    }

    /**
     * Collect the action source to handle client actions inside the call scope
     */
    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun CallControlScope.processCallActions(
        registration: Registration,
        actionSource: Flow<TelecomCallAction>,
    ) {
        actionSource.collect { action ->
            logger.d { "[processCallActions]: action: $action" }
            when (action) {
                is TelecomCallAction.Answer -> {
                    doAnswer(registration, action.isAudioCall)
                }

                is TelecomCallAction.Disconnect -> {
                    logger.d { "[doDisconnect] action: $action " }
                    disconnectOnce(registration, action.cause)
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
                            onCallInactive(registration)
                        }

                        is CallControlResult.Error -> {
                            updateOwnCall(registration) {
                                copy(errorCode = result.errorCode)
                            }
                        }
                    }
                }

                TelecomCallAction.Activate -> {
                    when (val result = setActive()) {
                        is CallControlResult.Success -> {
                            logger.d { "[processCallActions] CallControlResult.Success" }
                            onCallActive(registration)
                        }

                        is CallControlResult.Error -> {
                            logger.d {
                                "[processCallActions] CallControlResult.Error " +
                                    "errorCode: ${result.errorCode}"
                            }
                            updateOwnCall(registration) {
                                copy(errorCode = result.errorCode)
                            }
                        }
                    }
                }

                is TelecomCallAction.ToggleMute -> {
                    // We cannot programmatically mute the telecom stack. Instead we just update
                    // the state of the call and this will start/stop audio capturing.
                    updateOwnCall(registration) {
                        copy(isMuted = !isMuted)
                    }
                }
            }
        }
    }

    /**
     * Applies [transform] to the current state only if it is [registration]'s registered call.
     * Otherwise keeps the current state: another registration's call is not this one's to change.
     */
    private fun updateOwnCall(
        registration: Registration,
        transform: TelecomCall.Registered.() -> TelecomCall,
    ) {
        val telecomCallId = registration.telecomCallId ?: return
        _currentCall.update { call ->
            if (call is TelecomCall.Registered && call.id == telecomCallId) {
                call.transform()
            } else {
                call
            }
        }
    }

    /** Back to `None` once [registration] is over, if the current state is still its own. */
    private fun clearOwnCall(registration: Registration) {
        val telecomCallId = registration.telecomCallId ?: return
        _currentCall.update { call ->
            when (call) {
                is TelecomCall.Registered ->
                    if (call.id == telecomCallId) TelecomCall.None else call
                is TelecomCall.Unregistered ->
                    if (call.id == telecomCallId) TelecomCall.None else call
                TelecomCall.None -> call
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private suspend fun CallControlScope.doSwitchEndpoint(
        action: TelecomCallAction.SwitchAudioEndpoint,
    ) {
        logger.d { "[doSwitchEndpoint], action: $action" }
        // TODO once availableCallEndpoints is a state flow we can just get the value
        val call = _currentCall.value as? TelecomCall.Registered
        if (call == null) {
            logger.w { "[doSwitchEndpoint] the call is no longer registered; ignored" }
            return
        }
        val endpoints = call.availableCallEndpoints

        // Switch to the given endpoint or fallback to the best possible one.
        val newEndpoint = endpoints.firstOrNull { it.identifier == action.endpointId }

        if (newEndpoint != null) {
            requestEndpointChange(newEndpoint).also {
                when (it) {
                    is CallControlResult.Success -> {
                        logger.d {
                            "[doSwitchEndpoint] Endpoint ${newEndpoint.name} changed: $it"
                        }
                    }
                    is CallControlResult.Error -> {
                        logger.w {
                            "[doSwitchEndpoint] Endpoint ${newEndpoint.name} not changed: $it"
                        }
                    }
                }
            }
        }
    }

    /**
     * Disconnects [registration]'s Telecom call unless someone already has: a Disconnect action
     * and the ended signal both arrive on a hang-up, and Telecom's own disconnect callback has
     * core-telecom disconnect the Connection itself.
     *
     * Always on [TelecomRegistrations.endDispatcher], so no disconnect lands before Telecom's
     * `createConnection` has returned the Connection. Bounded by [DISCONNECT_TIMEOUT_MS_MAX]:
     * from Android 14 core-telecom waits for the platform's answer with no timeout, and a
     * platform that never answers would pin the registration (and the Call its callbacks hold)
     * for the process's life. Past it the registration's job is cancelled.
     */
    private suspend fun CallControlScope.disconnectOnce(
        registration: Registration,
        cause: DisconnectCause,
    ) {
        if (!registration.disconnectClaimed.compareAndSet(false, true)) {
            logger.d { "[disconnectOnce] already disconnected" }
            return
        }
        val result = withTimeoutOrNull(DISCONNECT_TIMEOUT_MS_MAX) {
            withContext(registrations.endDispatcher) { disconnect(cause) }
        }
        if (result == null) {
            logger.w { "[disconnectOnce] Telecom did not answer; ending the registration" }
            val telecomJob = registration.telecomJob
            checkNotNull(telecomJob) { "A disconnect before addCall ran" }
            telecomJob.cancel()
            return
        }
        logger.d { "[disconnectOnce] cause: ${cause.code}, result: $result" }
        updateOwnCall(registration) {
            TelecomCall.Unregistered(id, callAttributes, cause)
        }
    }

    private suspend fun CallControlScope.doAnswer(
        registration: Registration,
        isAudioCall: Boolean,
    ) {
        val callType = if (isAudioCall) {
            CallAttributesCompat.CALL_TYPE_AUDIO_CALL
        } else {
            CallAttributesCompat.CALL_TYPE_VIDEO_CALL
        }
        val result = answer(answerArgument(callType, Build.VERSION.SDK_INT))

        when (result) {
            is CallControlResult.Success -> {
                onCallAnswered(registration, callType)
            }

            is CallControlResult.Error -> {
                logger.w { "[CallControlScope.doAnswer] error with ${result.errorCode}" }
                updateOwnCall(registration) {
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
     * Telecom answered the call (or we did). After [end] it does nothing: the call was left, and
     * IncomingCallTelecomAction would send Accept for it, or make a new Call for its cid.
     */
    private fun onCallAnswered(registration: Registration, callType: Int) {
        logger.d { "[onCallAnswered] callType: $callType" }
        if (registration.isEnded) {
            logger.i { "[onCallAnswered] the call was left; ignored" }
            return
        }
        updateOwnCall(registration) {
            copy(isActive = true, isOnHold = false)
        }
        incomingCallTelecomAction.onAnswer(callId)
    }

    /**
     * Telecom disconnected the call; core-telecom disconnects the Connection itself after this.
     * After [end] it does nothing else: the call was left, and IncomingCallTelecomAction would
     * make a new Call for its cid to leave it again.
     */
    private fun onCallDisconnected(registration: Registration, cause: DisconnectCause) {
        logger.d { "[onCallDisconnected] with cause $cause" }
        registration.disconnectClaimed.set(true)
        if (registration.isEnded) {
            logger.i { "[onCallDisconnected] the call was left; ignored" }
            return
        }
        updateOwnCall(registration) {
            TelecomCall.Unregistered(id, callAttributes, cause)
        }
        incomingCallTelecomAction.onDisconnect(callId)
    }

    /**
     *  Check is see if we can make the call active.
     *  Other calls and state might stop us from activating the call
     */
    private fun onCallActive(registration: Registration) {
        logger.d { "[onCallActive]" }
        updateOwnCall(registration) {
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
    private fun onCallInactive(registration: Registration) {
        logger.d { "[onCallInactive]" }
        updateOwnCall(registration) {
            copy(
                errorCode = null,
                isOnHold = true,
            )
        }
    }

    internal companion object {
        /** Actions waiting for the call's collector; more are refused. Channel.BUFFERED's size. */
        const val ACTION_COUNT_MAX = 64

        /** core-telecom's own bound on a platform callback (CallSession, Android 14+). */
        const val DISCONNECT_TIMEOUT_MS_MAX = 5_000L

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
            callType == CallAttributesCompat.CALL_TYPE_VIDEO_CALL ->
                VideoProfile.STATE_BIDIRECTIONAL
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
