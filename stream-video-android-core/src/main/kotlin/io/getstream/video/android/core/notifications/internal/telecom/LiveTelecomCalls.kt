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

import io.getstream.video.android.core.internal.InternalStreamVideoApi
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.TelecomRegistrations
import kotlinx.coroutines.flow.StateFlow

/**
 * The calls this process has registered with Telecom and not yet left, for an app's own check
 * that none outlives its call (Empathy fork, fix 10). Leaving a call ends its registration; one
 * still here for a call the client no longer has as active or ringing was never left, and its
 * Telecom call would stay until the process dies ("Placing this call will end your call").
 */
@InternalStreamVideoApi
public object LiveTelecomCalls {

    /**
     * The cid of each call registered with Telecom and not yet left, each once, oldest first.
     * A registration is here from the moment it starts (before Telecom has created the call)
     * until it is left or over.
     */
    public val cids: StateFlow<List<String>>
        get() = TelecomRegistrations.process.liveCids

    /**
     * Ends the Telecom registrations of [cid] as leaving the call does: each Telecom call is
     * disconnected at once, or as soon as Telecom creates it, and given up after the same bound.
     * The client's call itself is not touched. Returns false when [cid] has no live registration.
     */
    public fun end(cid: String): Boolean = TelecomRegistrations.process.endLive(cid) > 0
}
