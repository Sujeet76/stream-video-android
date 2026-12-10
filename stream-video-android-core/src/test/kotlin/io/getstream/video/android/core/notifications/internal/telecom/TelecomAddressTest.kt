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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class TelecomAddressTest {

    @Test
    fun `the address keeps the app's scheme`() {
        assertEquals("sip", telecomAddress("sip").scheme)
    }

    @Test
    fun `the address carries no digit a Telecom build could dial`() {
        val address = telecomAddress("sip").schemeSpecificPart

        assertFalse(address.any { it.isDigit() })
        // Read as keypad letters it is not an emergency number either.
        val keypad = android.telephony.PhoneNumberUtils.convertKeypadLettersToDigits(address)
        assertFalse(
            listOf("112", "911", "000", "08", "110", "118", "119", "999", "100", "101", "102", "108").any {
                keypad.startsWith(it)
            },
        )
    }
}
