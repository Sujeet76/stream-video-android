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

package io.getstream.video.android.core.audio;

import androidx.annotation.NonNull;
import androidx.annotation.RestrictTo;

import com.twilio.audioswitch.AudioDevice;

/**
 * Builds AudioSwitch's devices, whose constructors are Kotlin-internal to AudioSwitch (public in
 * bytecode). {@link TelecomAudioRouter} needs them for devices that come from Telecom, not from
 * AudioSwitch: {@link StreamAudioDevice} holds one.
 */
@RestrictTo(RestrictTo.Scope.LIBRARY)
final class AudioDevices {
    private AudioDevices() {}

    @NonNull
    static AudioDevice bluetoothHeadset(@NonNull String name) {
        return new AudioDevice.BluetoothHeadset(name);
    }

    @NonNull
    static AudioDevice wiredHeadset() {
        return new AudioDevice.WiredHeadset("Wired Headset");
    }

    @NonNull
    static AudioDevice earpiece() {
        return new AudioDevice.Earpiece("Earpiece");
    }

    @NonNull
    static AudioDevice speakerphone() {
        return new AudioDevice.Speakerphone("Speakerphone");
    }
}
