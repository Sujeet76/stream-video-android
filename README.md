# Empathy's fork of Stream Video Android

This fork exists only to ship fixes to `stream-video-android-core` in the Empathy Android app before Stream
releases them. Branch `empathy/1.38.0` is Stream's `v1.38.0` tag plus these commits; nothing else changes. The app
builds the core module from a pinned commit of this branch (`scripts/vendor_stream_video.py` in the app's repository)
and takes every other Stream artifact from Stream's own repository.

| Fix | What went wrong | Seen |
|---|---|---|
| `CallMediaManager.monitorHeadset` selects a headset only when one connects, and falls back only when one disconnects | It selected a connected Bluetooth headset on every emission of the device list. Choosing Speaker makes the list emit again (the headset's name alternates between its product name and "Bluetooth" as SCO stops and starts), so the call went back to the headset about 0.5 s after the user picked Speaker | Samsung SM-E625F, Android 13, two handsfree headsets: Speaker snapped back 3 times in 4; with the fix 12 of 12 route changes held |
| `StreamVideoClient.endCall` retries once on a new connection after a network failure | A request that timed out on a pooled HTTP/2 connection made `Call.end()` only leave, so the other side saw a participant drop and waited for them instead of seeing the call end | Realme RMX3286 after a five-minute call: `end()` timed out after 5 s while the network was up; the next request, on a new connection, went through about a second later |
| A call registered with Telecom is routed by Telecom alone (`TelecomAudioRouter`); AudioSwitch only without Telecom or when registration fails, decided by the registration's state so the two never both route | AudioSwitch ran next to Telecom: two owners of the route, and its Bluetooth manager made main-thread AudioManager binder calls that blocked while Telecom moved the route | Samsung SM-E625F, Android 13, picking outputs in the app's sheet: 16 main-thread binder calls over 16 ms (worst 752 ms) before, none over 11 ms after |
| `TelecomCallController.onAnswer` answers with the registered call type; `JetpackTelecomRepository` passes a `VideoProfile` state below API 34 | A voice call was answered as video (the user may send video, and core-telecom 1.0.1's legacy path passes the call type to `setVideoState`), so Telecom moved it to the speaker | Realme RMX3286 and Samsung, Android 13: voice calls jumped to the speaker after the answer; with the fix they stay on the earpiece or headset |
| Telecom gets `<schema>:call` for every call instead of `<schema>:<call id>` | ColorOS reads an address's digits as a phone number: a call id starting with `08` (a default emergency number on a phone without a SIM card) made it block the call and open the system dialer, and the call ran without Telecom | Realme RMX3286, Android 13, no SIM: 1 call in 18, then every call with an `08` address; none with the fix |
| Audio setup waits only for a Telecom registration still in flight (`JetpackTelecomRepository.registering`); a call not registered at setup goes to AudioSwitch at once | Setup started the Telecom router whenever a repository existed and fell back to AudioSwitch after 3 s without routes: a failed registration left the call's first 3 s unrouted, and one landing after 3 s ran Telecom next to AudioSwitch | Review of the 3 s fallback; covered by `MicrophoneManagerTest` |
| Muting, pausing or resuming a microphone whose routing never started does not start it | `Call.leave()` disables the microphone, and that started AudioSwitch or the Telecom router (and its fallback) for calls that never joined: a declined ring, a call ended before it was answered | Review of `leave()` on unjoined calls; covered by `MicrophoneManagerTest` |
| Leaving a call stops its audio setup (`MicrophoneManager.stopRoutingSetup`), and `registering` is counted and stays true until `registerCall` is over | Leaving disconnects the call from Telecom, and a setup still waiting for the registration or for Telecom's first routes took that for Telecom dropping the call and started AudioSwitch for a call that was ending. A registration retried from `onException` (Android 17's fallback) was cleared by the failed one ending; the repository was published before it was marked pending; setup read the call before the flag | Review of the registration-state routing; covered by `MicrophoneManagerTest` and `JetpackTelecomRepositoryTest` |
| `StreamVideoClient.call()` creates a `Call` under a lock in a `ConcurrentHashMap`, cleanup removes only the `Call` it is given, and a Telecom registration whose coroutine never ran releases its mark (`launchMarkedRegistration`) | `call()` checked, read and wrote a plain map with no lock while it runs at once on the FCM worker (ring push), on IO (the socket's ring event, `queryCalls`, the re-watch) and on main. The ring push and the socket's ring raced, building two `Call`s for one cid: Telecom was registered on one while the join ran on the other, so AudioSwitch and Telecom both routed and leaving did not disconnect Telecom; the same race could throw an NPE or a `ConcurrentModificationException`. A mark whose coroutine was cancelled before dispatch kept `registering` true for good | Samsung SM-E625F and Realme RMX3286, 5 answered calls with the app in the foreground: one `call@` per cid on each phone (the socket created it, the push registered the same one with Telecom), Telecom alone routed, no Telecom call left after hang-up; covered by `CallRegistryConcurrencyTest` and `JetpackTelecomRepositoryTest` |
| Telecom registrations run in a process-wide scope (`TelecomRegistrations`), not the call's; leaving ends them (`JetpackTelecomRepository.end`, called by `TelecomCallController.leaveCall` whatever the state, and by a cancelled `registerCall`), which disconnects the Telecom call as soon as it exists; late Telecom callbacks and failures of a left call are ignored; a redial waits up to 1 s for an ending call | core-telecom 1.0.1 (1.1.0 has the same code) leaks the call when `addCall`'s coroutine is cancelled. Cancelled while waiting for the connection: the pending request is removed only on a timeout, so Telecom still gets a Connection whose callbacks run on the cancelled context and never disconnect. Cancelled while registered, before the Disconnect action ran: `addCall` throws without disconnecting. The call's cleanup cancels its scope right after a leave, so a call cut within about a second stayed DIALING or RINGING, then DISCONNECTING, until the process died, and every later call showed "Placing this call will end your call" and failed. A second line of defence for the app: `LiveTelecomCalls` (`@InternalStreamVideoApi`) lists the cids of the registrations not yet left and ends one by cid through the same path as a leave, so the app can end any whose call the client no longer has and report it | Samsung SM-E625F and Realme RMX3286, Android 13, 15-30 calls each cut within a second: `dumpsys telecom` kept one leaked self-managed call on each; with the fix about 220 calls cut at 0-1000 ms left none; covered by `JetpackTelecomRepositoryTest` |

The first two and the last one are still present upstream in v1.39.0. Drop this fork once a Stream release carries equivalent fixes, and never
open pull requests from it as is: upstream changes go through Stream's own process.

---

# Official Android SDK for [Stream Video](https://getstream.io/video/docs/)

<img src=".readme-assets/Github-Graphic-Android.jpg" alt="Stream Video for Android Header image" style="box-shadow: 0 3px 10px rgb(0 0 0 / 0.2); border-radius: 1rem" />

<p align="center">
  <a href="https://github.com/GetStream/stream-video-android/actions/workflows/artifact-upload.yaml"><img src="https://github.com/GetStream/stream-video-android/actions/workflows/artifact-upload.yaml/badge.svg" /></a>
  <a href="https://android-arsenal.com/api?level=24"><img alt="API" src="https://img.shields.io/badge/API-24%2B-brightgreen.svg?style=flat"/></a>
  <a href="https://github.com/GetStream/stream-video-android/releases"><img src="https://img.shields.io/github/v/release/GetStream/stream-video-android" /></a>
</p>

<p align="center">
  <a href="https://deepwiki.com/GetStream/stream-video-android"><img src="https://deepwiki.com/badge.svg" alt="Ask DeepWiki"></a>
</p>

<div align="center">

![stream-video-android-core](https://img.shields.io/badge/stream--video--android--core-12.94%20MB-lightgreen)
![stream-video-android-ui-xml](https://img.shields.io/badge/stream--video--android--ui--xml-5.64%20MB-lightgreen)
![stream-video-android-ui-compose](https://img.shields.io/badge/stream--video--android--ui--compose-6.18%20MB-lightgreen)

</div>

This is the official Android SDK for [Stream Video](https://getstream.io/video?utm_source=Github&utm_medium=Github_Repo_Content_Ad&utm_content=Developer&utm_campaign=Github_Android_Video_SDK&utm_term=DevRelOss), a service for building video calls, audio rooms, and live-streaming applications. This library includes both a low-level video SDK and a set of reusable UI components.
Most users start with the Compose UI components and fall back to the lower-level API when they want to customize things.

<a href="https://getstream.io?utm_source=Github&utm_medium=Github_Repo_Content_Ad&utm_content=Developer&utm_campaign=Github_Android_Video_SDK&utm_term=DevRelOss">
<img src="https://user-images.githubusercontent.com/24237865/138428440-b92e5fb7-89f8-41aa-96b1-71a5486c5849.png" align="right" width="12%"/>
</a>

## 🛥 What is Stream?

Stream allows developers to rapidly deploy scalable feeds, chat messaging and video with an industry leading 99.999% uptime SLA guarantee.

Stream provides UI components and state handling that make it easy to build video calling for your app. All calls run on Stream's network of edge servers around the world, ensuring optimal latency and reliability.

## 🛠️ Installation

Releases are published to the [Stream Maven repository](https://browse.stream-io-repo.com/releases/stream-video-android). Add it to your `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories {
        google()
        mavenCentral()
        maven("https://stream-io-repo.com")
    }
}
```

Earlier versions remain available from Maven Central.

## 📕 Tutorials

With Stream's video components, you can use their SDK to build in-app video calling, audio rooms, audio calls, or live streaming. The best place to get started is with their tutorials:

- **[Video & Audio Calling Tutorial](https://getstream.io/video/docs/android/tutorials/video-calling?utm_source=Github&utm_medium=Github_Repo_Content_Ad&utm_content=Developer&utm_campaign=Github_Android_Video_SDK&utm_term=DevRelOss)**
- **[Audio Rooms Tutorial](https://getstream.io/video/docs/android/tutorials/audio-room?utm_source=Github&utm_medium=Github_Repo_Content_Ad&utm_content=Developer&utm_campaign=Github_Android_Video_SDK&utm_term=DevRelOss)**
- **[Livestreaming Tutorial](https://getstream.io/video/docs/android/tutorials/livestream?utm_source=Github&utm_medium=Github_Repo_Content_Ad&utm_content=Developer&utm_campaign=Github_Android_Video_SDK&utm_term=DevRelOss)**

If you're interested in customizing the UI components for the Video SDK, check out the **[UI Cookbook](https://getstream.io/video/docs/android/ui-cookbook/overview?utm_source=Github&utm_medium=Github_Repo_Content_Ad&utm_content=Developer&utm_campaign=Github_Android_Video_SDK&utm_term=DevRelOss)**.

## 📱 Previews

<p align="center">
<img src="https://github.com/GetStream/stream-video-android/assets/24237865/b7ffc91c-10c5-4d02-8714-d18a5b4c9e00" width="32%"/>
<img src="https://github.com/GetStream/stream-video-android/assets/24237865/a5741658-8f51-4506-92b7-c0e8098725f3" width="32%"/>
<img src="https://github.com/GetStream/stream-video-android/assets/24237865/3cc08121-c8c8-4b71-8a96-0cf33b9f2c68" width="32%"/>
</p>

## 👔 Sample Projects

You can find sample projects below that demonstrates use cases of Stream Video SDK for Android:

- [Demo App](https://github.com/GetStream/stream-video-android/tree/develop/demo-app): Demo App demonstrates Stream Video SDK for Android with modern Android tech stacks, such as Compose, Hilt, and Coroutines.
- [Android Video Samples](https://github.com/GetStream/Android-Video-Samples): Provides a collection of samples that utilize modern Android tech stacks and Stream Video SDK for Kotlin and Compose.
- [WhatsApp Clone Compose](https://github.com/getstream/whatsapp-clone-compose): WhatsApp clone project demonstrates modern Android development built with Jetpack Compose and Stream Chat/Video SDK for Compose.
- [Twitch Clone Compose](https://github.com/skydoves/twitch-clone-compose): Twitch clone project demonstrates modern Android development built with Jetpack Compose and Stream Chat/Video SDK for Compose.
- [Meeting Room Compose](https://github.com/GetStream/meeting-room-compose): A real-time meeting room app built with Jetpack Compose to demonstrate video communications.
- [Audio Only Demo](https://github.com/GetStream/audio-call-sample-android): A sample implementation of an audio-only caller application with Android Video SDK. 

## 👩‍💻 Free for Makers 👨‍💻

Stream is free for most side and hobby projects. To qualify, your project/company needs to have < 5 team members and < $10k in monthly revenue. Makers get $100 in monthly credit for video for free.
For more details, check out the [Maker Account](https://getstream.io/maker-account?utm_source=Github&utm_medium=Github_Repo_Content_Ad&utm_content=Developer&utm_campaign=Github_Android_Video_SDK&utm_term=DevRelOss).

## 💡Supported Features💡

Here are some of the features we support:

* Developer experience: Great SDKs, docs, tutorials and support so you can build quickly
* Edge network: Servers around the world ensure optimal latency and reliability
* Chat: Stored chat, reactions, threads, typing indicators, URL previews etc
* Security & Privacy: Based in USA and EU, Soc2 certified, GDPR compliant
* Dynascale: Automatically switch resolutions, fps, bitrate, codecs and paginate video on large calls
* Screensharing
* Picture in picture support
* Active speaker
* Custom events
* Geofencing
* Notifications and ringing calls
* Opus DTX & Red for reliable audio
* Webhooks & SQS
* Backstage mode
* Flexible permissions system
* Joining calls by ID, link or invite
* Enabling and disabling audio and video when in calls
* Flipping, Enabling and disabling camera in calls
* Enabling and disabling speakerphone in calls
* Push notification providers support
* Call recording
* Broadcasting to HLS

## 🗺️ Roadmap

Video roadmap and changelog is available [here](https://github.com/GetStream/protocol/discussions/127). 

### 0.2.0 milestone

- [X] Publish app on play store
- [X] Example Button to switch speakerphone/earpiece (Jaewoong)
- [X] Chat Integration (Jaewoong)
- [X] Automatically handle pagination and sorting on > 6 participants in the sample app (Daniel)
- [X] Buttons to simulate ice restart and SFU switching (Jaewoong)
- [X] Bug: java.net.UnknownHostException: Unable to resolve host "hint.stream-io-video.com" isn't throw but instead logged as INFO (Daniel)
- [X] Bug: Call.join will throw an exception if error is other than HttpException
- [X] Report version number of SDK on all API calls (Daniel)
- [X] Bug: screensharing is broken. android doesn’t receive/render (not sure) the screenshare. video shows up as the gray avatar
- [X] support settings.audio.default_device (Daniel)
- [X] Bug: Sample app has a bug where we don't subscribe to call changes, we need to use call.get in the preview screen so we know the number of participants (Daniel)
- [X] Buttons to simulate ice restart and SFU switching (Jaewoong)
- [X] Local Video disconnects sometimes (ICE restarts issue for the publisher. we're waiting for the backend support) (Thierry)
- [X] Deeplink support for video call demo & dogfooding app (skip auth for the video demo, keep it for dogfooding) (Jaewoong)
- [X] XML version of VideoRenderer (Jaewoong)
- [X] sortedParticipants stateflow doesn't update accurately (Thierry)
- [X] Reactions
- [X] Bug: screenshare is not removed after it stops when a participant leaves the call (Thierry) (probably just dont update the state when the participant leaves)
- [X] Speaking while muted stateflow (Daniel)
- [X] Bluetooth reliability
- [X] Cleanup the retry behaviour in the RtcSession
- [X] SDK development guide for all teams

### 0.3.0 milestone

- [X] Finish usability testing with design team on chat integration (Jaewoong)
- [X] Pagination on query members & query call endpoints (Daniel)
- [X] Livestream tutorial (depends on RTMP support) (Thierry)
- [X] local version of audioLevel(s) for lower latency audio visualizations(Daniel)
- [X] Complete integration with the video demo flow
- [X] Pagination on query members & query call endpoints (Daniel)
- [X] Enable ice restarts for publisher and subscriber
- [X] Ringing: Finish it, make testing easy and write docs for common changes (Daniel)
- [X] Bug: Screensharing on Firefox has some issues when rendering on android (Daniel)
- [X] Bug: Screensharing scaling and zoom doesn't work (Daniel)

### 0.4.0 milestone

- [X] Screensharing from mobile
- [X] Picture of the video stream at the highest resolution + docs on how to add a button for this (Daniel)
- [X] Audio & Video filters. Support  (Daniel)
- [X] Implement Chat overlay for Dogfooding (Jaewoong)
- [X] Migrate Stream Chat SDK v6 stable (Jaewoong)
- [X] Add Dogfooding instructions + directs Google Play (Jaewoong)
- [X] Support participant.custom field which was previously ignored. ParticipantState line 216 (Daniel)
- [X] Default livestream player UI + docs (Jaewoong)
- [X] Reaction dialog API for Compose (Jaewoong)
- [X] Android SDK development.md cleanup (Jaewoong)
- [X] Upgrade to more recent versions of webrtc (Jaewoong/Kanat)
- [X] Review foreground service vs backend for audio rooms etc. (Aleks)
- [X] Enable SFU switching
- [X] Support R8 full mode
- [ ] Logging is too verbose (rtc is very noisy), clean it up to focus on the essential for info and higher (Daniel)

### 0.5.0 milestone

- [X] Improve Compose UI SDK performance by marking WebRTC models as stable.
- [X] Development token to support a development environment

### 1.0.0 milestone

- [X] Blur & AI video filters
- [X] Analytics and stats for calls
- [X] New `StreamCallActivity` for easier integration 

### 1.1.0 milestone
- [X] Noise cancelling support
- [X] Session timers
- [X] Transcriptions
- [X] Manual quality selection

### After 1.1.x release
- [ ] Test coverage
- [ ] Support for closed captions
- [ ] Android Telecom framework integration
- [ ] Codec negotiation
- [ ] Setup testing infrastructure (more devices)
- [ ] Camera controls

## 💼 We are hiring!

We've recently closed a [\$38 million Series B funding round](https://techcrunch.com/2021/03/04/stream-raises-38m-as-its-chat-and-activity-feed-apis-power-communications-for-1b-users/) and we keep actively growing.
Our APIs are used by more than a billion end-users, and you'll have a chance to make a huge impact on the product within a team of the strongest engineers all over the world.
Check out our current openings and apply via [Stream's website](https://getstream.io/team/#jobs).

## License

```
Copyright (c) 2014-2024 Stream.io Inc. All rights reserved.

Licensed under the Stream License;
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

   https://github.com/GetStream/stream-video-android/blob/main/LICENSE

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```
