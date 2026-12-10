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

import android.net.Uri
import androidx.core.net.toUri
import io.getstream.video.android.core.internal.InternalStreamVideoApi

data class TelecomConfig(val schema: String)

/**
 * The address Telecom gets for every call: [TelecomConfig.schema] and a fixed name with no digits, never the call
 * id. Some Telecom builds read an address's digits as a phone number: ColorOS on a phone without a SIM card takes a
 * call id starting with `08` for an emergency number, blocks the call and opens the system dialer with it, and an
 * id's digits can start like any emergency number (112, 911, 100, ...). Nothing reads the address back. Letters
 * only, and ones that on a keypad (`2255`) make no emergency number either.
 */
internal fun telecomAddress(schema: String?): Uri = "$schema:$TELECOM_ADDRESS_NAME".toUri()

internal const val TELECOM_ADDRESS_NAME = "call"

@InternalStreamVideoApi
enum class TelecomIntegrationType {
    JETPACK_TELECOM,
}
