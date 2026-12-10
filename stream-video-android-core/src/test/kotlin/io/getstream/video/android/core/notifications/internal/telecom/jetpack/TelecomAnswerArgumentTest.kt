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

import android.os.Build
import android.telecom.VideoProfile
import androidx.core.telecom.CallAttributesCompat
import io.getstream.video.android.core.notifications.internal.telecom.jetpack.JetpackTelecomRepository.Companion.answerArgument
import org.junit.Assert.assertEquals
import org.junit.Test

class TelecomAnswerArgumentTest {

    @Test
    fun `below Android 14 a voice call is answered audio only, not as STATE_TX_ENABLED`() {
        val argument =
            answerArgument(CallAttributesCompat.CALL_TYPE_AUDIO_CALL, Build.VERSION_CODES.TIRAMISU)

        assertEquals(VideoProfile.STATE_AUDIO_ONLY, argument)
    }

    @Test
    fun `below Android 14 a video call is answered bidirectional`() {
        val argument =
            answerArgument(CallAttributesCompat.CALL_TYPE_VIDEO_CALL, Build.VERSION_CODES.O)

        assertEquals(VideoProfile.STATE_BIDIRECTIONAL, argument)
    }

    @Test
    fun `from Android 14 the call type goes to the platform as it is`() {
        val sdk = Build.VERSION_CODES.UPSIDE_DOWN_CAKE

        assertEquals(
            CallAttributesCompat.CALL_TYPE_AUDIO_CALL,
            answerArgument(CallAttributesCompat.CALL_TYPE_AUDIO_CALL, sdk),
        )
        assertEquals(
            CallAttributesCompat.CALL_TYPE_VIDEO_CALL,
            answerArgument(CallAttributesCompat.CALL_TYPE_VIDEO_CALL, sdk),
        )
    }
}
