<div align="center">

<img src="docs/assets/readme-hero.svg" alt="Hermes Voice banner: a Watch connects to a Phone, which connects to a Hermes dashboard" width="860">

# Hermes Voice

**Talk to your Hermes dashboard by voice or text, from an Android Phone and a Wear OS Watch.**

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE) ![Kotlin](https://img.shields.io/badge/Kotlin-1.9.22-7F52FF?logo=kotlin&logoColor=white) ![Android](https://img.shields.io/badge/Android-Phone-3DDC84?logo=android&logoColor=white) ![Wear OS](https://img.shields.io/badge/Wear%20OS-Watch-4285F4)

**English** · [한국어](README.ko.md)

[Features](#features) · [How it works](#how-it-works) · [Getting started](#getting-started) · [Headset mode](#headset-mode) · [Build and test](#build-and-test)

</div>

Hermes Voice is an experimental Android app with a Wear OS companion. The Phone signs in to a compatible [Hermes](#how-it-works) dashboard and manages the conversations the app creates, plus existing Hermes sessions whose `created_source` was set to the app's marker. The Watch records on the watch itself, reads those conversations and plays replies, and it relies on the paired Phone to relay its requests to Hermes. It never connects to Hermes directly.

## Features

- **Text chat** with attachments (up to 6 per message, 10 MiB each) and paged conversation history.
- **Manual voice**: tap to toggle recording on the Phone, or use a one-second long press on the Watch. Speech is transcribed and spoken back using the speech providers configured on your dashboard.
- **Sessions made elsewhere**: a session started in the terminal, Desktop or Discord shows up here after its `created_source` is set to `recorder-phone` on the server. See [Sessions made elsewhere](#sessions-made-elsewhere).
- **Voice routing** (on by default, can be turned off): a regular voice request goes directly to the conversation selected when recording starts on that device. With no selection, automatic routing can pick or create a conversation. With no selection and routing off, the request is refused.
- **Optional hands-free use**: a wake phrase, listening in the background, and later replies. All are off by default.
- **Settings on both devices**: appearance, which replies are spoken, and the wake phrase and Watch options, which are set on the Phone and synced to the Watch.
- **Private headset output** with headset recording controls (off by default). See [Headset mode](#headset-mode).

## How it works

```text
Watch  ──Wear Data Layer──▶  Phone  ──HTTPS / WebSocket──▶  Hermes dashboard
(record, play, read)         (sign-in, conversations,        (STT, TTS, sessions)
                              voice routing)
```

Regular voice turns follow this path.

```text
Phone or Watch captures its own selection at turn start
  ├─ Selected → transcribe → acknowledge → recheck selection and access → submit to that conversation
  └─ No selection
       ├─ Automatic routing on  → transcribe → router → acknowledge → submit
       └─ Automatic routing off → ask the user to select a conversation
```

- The Phone authenticates with the dashboard and calls its APIs directly. Each conversation is a dashboard session whose `created_source` is the app's marker, and the app uses a session only while the server shows that marker; the Phone's local registry only keeps its voice name and archived state.
- The Watch exchanges messages only with its paired Phone, which relays its requests to Hermes. It stores no dashboard credentials and never connects to Hermes directly.
- Speech uses the dashboard's configured speech-to-text and text-to-speech. If a provider is unavailable or misconfigured, voice turns can fail.

## Getting started

1. Install the Phone and Watch builds. Both must use the same application ID (`com.rumi.hermesvoice`) **and** the same signing key, or the Data Layer will not deliver between them. See [Build and test](#build-and-test).
2. On the Phone, open **Settings** and enter your dashboard URL, for example `https://hermes.example.com/`. You can also enter a Hermes profile.
   - Use HTTPS. Plain HTTP is accepted only for loopback or Tailscale (`100.64.0.0/10`) addresses. URLs with embedded credentials are rejected.
3. Tap **Sign in**. The system browser opens the dashboard's own login page (a native-app flow with PKCE). The dashboard must support this flow. The app never sees your password and has no embedded passwords or API keys.
4. On the list, tap **+** (New conversation). The same chat screen opens with no conversation yet. Send your first message there: the routing session puts it in one of your conversations or creates a new one, names it and gives it a voice alias (lowercase letters, digits, `-` or `_`, up to 32 characters). Automatic voice routing uses these aliases.
5. Tap **Talk** on the Phone to start recording, and tap again (**Stop & send**) to send. On the Watch, press and hold still for one second anywhere on the main screen to start recording, then do the same again to stop and send. It is a toggle: releasing the press does not stop the recording.

The sign-in token is stored with an Android Keystore key, excluded from backup and device transfer, and bound to one dashboard URL and profile.

## Voice and the Watch

- **A voice turn.** The dashboard transcribes usable audio. If the sending device had a selected conversation at capture start, the app sends the original transcript there after a short spoken acknowledgement and revalidates the selection and account before submitting. Changed or unavailable selections stop delivery. With no selection and automatic routing on, the hidden routing session picks or creates a destination and prepares the request. Its reply must be a strict JSON object. The original transcript stays with the turn. With no selection and routing off, the app asks you to select one.
- **Where replies play.** By default, on the device that sent the latest accepted voice request. If that is the Watch and it cannot be reached, the reply is not played on the Phone instead. The exception is [Headset mode](#headset-mode) on the Phone, which routes spoken answers to the headset.
- **Watch reader.** The Watch shows your app-owned conversations. Opening the app shows the list. Swipe left to switch between the list and the selected conversation. In a conversation, swipe right or press Back to return to the list; on the list, either sends the app to the background. Switching between the list and a conversation, like selecting one, ends an active Watch Live call on the Watch first, as a hang-up does: authorised routing and accepted Hermes work continue, and their results may reopen Watch Live. A swipe that changes nothing, or sending the app to the background, does not end it. It keeps every message it showed, older pages too, on its own storage and shows them again without the Phone, and older messages keep loading past 200.
- **Wake phrase** (off by default, set on the Phone). **Listen on** chooses Off, Watch, Phone or Both. Phrases are shared by both devices. By default it listens only while that device's app is open.
- **Background use** (all off by default). The Phone can keep listening with the app closed or the screen off, and the Watch can keep a background session. This needs an on-device speech recognizer, shows a notification with **Stop**, and starts only from the open app.

## Sessions made elsewhere

Hermes keeps two labels on every session. `source` says which client the session is routed through now (`discord`, `tui`, `recorder-phone`, ...) and other clients can change it. `created_source` is written once when the row is created and is kept. The app decides by `created_source` alone: a session is listed and usable when its `created_source` is `recorder-phone` (the marker), whatever its `source` says. `source`, a local registration and an earlier conversation of this app never stand in for it. Conversations made in this version carry the marker already; ones made by earlier builds whose `created_source` is empty or different need it set by hand.

- **Using a session made elsewhere.** Someone with write access to the Hermes database sets that session's `created_source` to `recorder-phone` (see [docs/created-source-marker.md](docs/created-source-marker.md) for the backup, transaction, checks and rollback). On the next Refresh or launch the Phone adds it with its existing history, gives it a voice alias made from its title (a short suffix is added when that alias is taken) and saves it in the local registry in one write. The app creates, copies, renames and sends nothing, and changes neither `source` nor Discord routing. The Watch shows a session only after the Phone has added it.
- **What the marker means.** It makes a session eligible; it does not mean this app created it, and the app does not say so. Setting `created_source` by hand replaces the record of where the session began, so do it only for sessions you mean to use here, and keep a backup. Do not mark scheduled-job, Kanban, sub-agent, routing or other internal sessions. The hidden routing session is told apart by its own `created_source` (`recorder-phone-router`), never by its current `source`.
- **After it is added.** The local registry keeps the alias and the exact id. `source` no longer matters: a listed session stays usable when Discord or another client changes it. If the marker is taken off, the next send or voice request to it is refused and it leaves the list and the voice destinations; the registry entry (its place among the 100 and its alias) is kept and the session returns when the marker does. A turn that was already accepted is not cancelled by this.
- **Compression.** When Hermes compresses a conversation, the list shows its newest part. The app follows it only through the server's own compression link (parent ended with reason `compression`, child started at or after that), and the marker is read from the root of that chain, so put it on the original (root) session. An id selected before a compression is not moved automatically.
- **Older servers and gaps.** Without a `created_source` value (an older server, or an empty value) a session is not added or used, including conversations made in this app and ones whose `source` is `recorder-phone`. The app sends no `source` filter; the dashboard's list leaves out hidden rows, sub-agent runs and compression continuations. The app reads the dashboard's sessions page by page to the end of its list, shows each conversation as soon as its page has been read, and says when reading stopped early. At most 100 conversations are active; further marked sessions are counted and left out until one is archived. Archived sessions are not added.
- **A session in use elsewhere.** Only one Hermes process can write to a session at a time. When the terminal or another Hermes runtime is using it, a send is refused with "currently in use in the TUI or another Hermes runtime. Release or close it there and retry." The text stays in the failed-send list for retry and nothing was sent. The app does not take the session over, send it elsewhere or resend it by itself. A send from this app does not guarantee a Discord broadcast or physical delivery. A timeout while opening a session is reported as a timeout, not as in use.

## Headset mode

**Use headset** is in the Phone's Settings and is **off by default**. It applies when it is on and a personal audio output (wired, USB or Bluetooth headphones or a headset) is currently connected to the Phone. Android cannot reliably distinguish some Bluetooth headsets from speakers or car audio, so enable this only for a headset you intend to use privately. With earbuds, check that they are worn and connected first; the app does not check wear sensors.

While it applies:

- **Answers play privately on the Phone.** Every spoken answer goes only to that headset: answers to requests spoken on the Phone or on the Watch, later replies, and answers to messages you type. Nothing plays on the Watch's speaker or the Phone's speaker, and the Watch is asked to stay silent. If the headset disconnects, the answer stops and is not moved to a speaker. The answer text remains available; notifications depend on Android settings. This does not lengthen how long a conversation is followed.
- **Headset buttons.** An accepted **PLAY** or **PAUSE** toggles the Phone's current recording: it starts one when idle and stops it while recording. A press delivered twice counts once.
- **Cues.** One private ding marks the start of a recording and two mark its stop. They play only on the headset and are not part of the recorded request.
- **Watch recording continues independently.** The Watch can still record and submit its own requests, and the Phone's headset mode does not turn that off. Its answers are played on the headset.

Caution: whether buttons work with the screen off or the app in the background depends on Android admitting the microphone foreground service and on the device's power policy, and another media app can take over the media button. A connected Bluetooth output alone does not show that its microphone is used for recording. No specific headset model is promised.

## Build and test

| Item | Version |
| --- | --- |
| JDK | 17 |
| Kotlin | 1.9.22 |
| Android Gradle Plugin | 8.13.2 |
| Gradle | 8.13, installed separately (**no Gradle wrapper**) |
| Android SDK | Platform 35 (`compileSdk` and `targetSdk` 35) |
| `minSdk` | Phone 29, Watch 30 |

Point Gradle at your Android SDK with `ANDROID_HOME` or an untracked `local.properties` containing `sdk.dir=...`. Then build both debug APKs:

```sh
gradle --no-daemon :phone:assembleDebug :watch:assembleDebug
```

Both are signed with your local debug keystore. They must use the same one for the Watch link to work. Dependencies resolve from Google Maven and Maven Central.

Run the pure-JVM core tests with Gradle:

```sh
gradle :core:test
```

Or without Gradle or the Android SDK, using `scripts/core-jvm-check.sh`. It needs `java`, `curl`, `python3` and `sha256sum`, and it checks every jar by SHA-256. It checks only `:core`.

```sh
# First run: FETCH=1 downloads kotlinc 1.9.22 and the pinned jars into the tools directory.
HERMES_VOICE_TOOLS="$HOME/.cache/hermes-voice-tools" FETCH=1 scripts/core-jvm-check.sh

# Later runs reuse the tools directory. Optional environment variables:
#   HERMES_VOICE_WORK=<dir>  build output directory (default: a new temporary directory)
#   TMPDIR=<dir>             temporary directory for the compiler and JVM
#   COMPILE_ONLY=1           compile the core without running the tests
HERMES_VOICE_TOOLS="$HOME/.cache/hermes-voice-tools" scripts/core-jvm-check.sh
```

The Phone and Watch UI tests run under Robolectric and need extra test dependencies. See [android-test-harness/README.md](android-test-harness/README.md). The [`verification/`](verification) directory holds source manifests and test-overlay patches for earlier snapshots.

## Repository structure

| Path | Contents |
| --- | --- |
| `core/` | Pure Kotlin/JVM library and its tests: sign-in, dashboard clients, sessions, chat, voice orchestration, settings, Phone↔Watch contract |
| `phone/` | Android app (Jetpack Compose): sign-in, conversations, chat, voice, settings, headset controls, Watch bridge. Has its own Android tests |
| `watch/` | Wear OS app (Compose for Wear OS): conversation reader, voice, optional wake phrase, playback. Has its own Android tests |
| `scripts/` | `core-jvm-check.sh`, the Gradle-free core check |
| `android-test-harness/` | Test-only Gradle additions for the Robolectric tests |
| `verification/` | Source manifests and test-overlay patches |
| `docs/assets/` | README artwork |

## Later replies

With Live ON, automatic session-reply audio still stays off when this Phone's latest positively delivered user request was typed. Text, history, reply reception and resident notifications remain. Drafts and proven-unsent requests do not change that mode; uncertain sends hold automatic audio without authorizing a resend. A later positively delivered voice request can admit fresh replies, not resurrect text-suppressed debt. This is the current installation/account and paired-return scope, not knowledge of other clients. Fully row/UID-less completions are preserved separately rather than deduplicated by equal text, so indistinguishable duplicates may be delivered twice. See [the Live guide](LIVE.ko.md).

<details>
<summary>How optional later replies are played</summary>

**Speak later replies** is off by default. It is this phone's own consent, and a restored or transferred install starts with it off. While it is on, the app follows a conversation for a set time after a request is delivered and speaks each later assistant reply that arrives in that time. The follow time is set under **Follow for** and can be 1 minute to 3 days. It is 30 minutes by default.

- **Order and limits.** One later reply is prepared or played at a time, in arrival order: per
  followed request one being prepared or played plus 4 waiting, and at most 8 in all. Any more are reported as not played.
- **Where it plays.** On the device of the latest accepted voice request, or on the headset when [Headset mode](#headset-mode) applies. It waits while a voice request is in flight and while something records on the device it will play on. It does **not** wait for the other device: a reply may play on the Watch while the Phone records, or the other way around.
- **Start bound.** A reply may only **begin within 10 minutes of its arrival**, once the speaker is free and the target's microphone is not in use. If it cannot, it is reported as not played.
- **No total time limit.** After it begins, a reply is **not cut by
  a total time**. A long reply is split into pieces that are synthesized and played one after another. A failure, a disconnect, Stop or turning the option off ends it.
- **Power.** Each unit of speaking one piece asks Android to keep the CPU awake for at most 7 minutes 5 seconds, renewed per piece, and releases it when the unit ends. Waiting for the server to generate a piece's speech holds no CPU, microphone or audio focus.
- **When it is lost.** Nothing that arrives after the follow time is spoken. If the dashboard connection drops, later output is missed from then on. If Android ends the Phone app's process, everything waiting is lost. A reply to something sent from another Hermes client to the same conversation can also be spoken, because Hermes does not mark which request a reply belongs to.
- **When it stops.** Sending a new message to that conversation ends the follow. Turning the option off or pressing Stop on the background relay or background listening ends every follow and every waiting reply.

</details>

## Known limitations

- Development (debug) builds: no release signing or minification is configured.
- The Watch needs a paired Phone that runs this app. The Wear Data Layer needs Google Play services on both devices.
- Wake-phrase listening uses each device's platform speech recognizer, window after window. It is not a dedicated low-power hotword engine. Android may stop background listening, and battery use has not been measured.
- Background recording and listening need the app to be started from the foreground, and they stop after a force stop, a permission change or a device restart.
- The hands-free ending of a recording is based on loudness, not on understanding speech.
- Replies are matched to requests by order. The gateway sends no per-request ID.
- Hermes server-initiated requests, such as tool approvals, are not answered.
- Actual device behavior (screen off, Doze, hardware headsets, battery cost) has not been verified for every device.

## License

[MIT](LICENSE). Copyright (c) 2026 Junsung-Lee-coder.

## GPT-Live

Phone and Watch have independent Live-mode switches and keep their existing Talk control. An ordinary Watch call runs on the Watch's own WebRTC connection over its default internet route, while the Phone keeps the sign-in and asks for the session; a private or headset route uses the paired Wear channel and the Phone's network instead, and a failed direct call never falls back to that relay. Live prefers the selected playback device's OS-exposed microphone. A Phone-connected private headset may supply Watch-origin input only after exact Watch capture-hold confirmation, Phone microphone permission/foreground admission and actual AudioRecord source verification. No exposed or confirmed input means an explicit original-device microphone fallback, never silent built-in Phone capture for Watch origin. Ordinary Watch microphone relay requires no Phone input permission. Private output remains exclusive, and input route loss requires a new Talk rather than mixing microphones. Origin, wake/work/final identities remain unchanged. See [Live guide](LIVE.ko.md) for idle, late-answer revalidation and privacy. Native doubles do not prove physical routing or provider sessions.

**Direct talk and the request.** Live is told to answer small talk, brainstorming and simple questions itself; what the model actually does is up to the model. Backend work runs serially, Live then the routing agent then a Hermes conversation, while Live's audio goes on. On each delegation the app gives the routing session the call's transcript with its speakers, the work already handed over and the current conversations, all as data. The agent resolves follow-ups, a "yes" and corrections, writes the request and picks the conversation, or asks a question, or finds no work. The app reads no meaning from the words: it maps the alias to the real conversation, re-checks it, and sends only that request once, with the transcript as separate context. A question reaches the user through the same Live connection, and nobody has to repeat a set sentence or title. A malformed or empty decision, an unlisted destination or no answer sends nothing, and Live is asked to check with the user. The agent is a model: it can word a request badly or pick the wrong conversation, and the app cannot tell. One destination per call stays. Hanging up closes the microphone and media at once and does not stop work already delegated: routing finishes, the request is sent once, and both the handoff and the worker's result can reopen Live within the Follow-for window (1 minute to 3 days, 30 minutes by default), on the device that delegated that work, with a fresh connection and fresh admission. A later reply in that conversation comes back the same way, told as that conversation's reply: the app does not ask which task it answers. Each row is told once, so equal words in two rows are told twice. With two devices' work in one conversation each row goes once to one device: a submission's own answer to the device that sent it unless the conversation's reply feed already gave that row out, and any other reply to the device that delegated last. No reply waits for a task to finish. An automatic end, Back, Settings, the relay's or standby's Stop and the Speak later replies toggle change none of that. A hung-up call with nothing delegated stays closed. While Live is on, a notification-backed service keeps receiving those replies; hanging up ends media only, Live off ends only Live's part of it and leaves separately enabled wake listening and the relay alone, and Live on by itself starts no call, provider audio or microphone. **늦은 답변 재생 시 Live 마이크 켜기** (Phone settings, off by default): off, a late reply plays with no Live microphone, even without the microphone permission; on, it also opens the microphone under the current permission and private-audio rules. Turning it off during that playback closes only that microphone. Changing it starts nothing and does not affect a call started by Talk or a wake phrase. Live off on that device, a headset policy change, sign-out or an account change during routing discards the decision, and the request is reported as not submitted in text and an alert. A turn that ends in error or is interrupted is told as unfinished, and a submission whose result cannot be attributed says so. What Live cannot say is kept as on-screen text and a notification, with a count when there are several or some were not kept, and it is tried again on a new result or when the app comes to the foreground; a Talk on that device hears it. While Live is on, a notification-backed service keeps the app receiving replies, with no call or microphone until one is needed. Android may still refuse that service or the microphone in the background or stop the app, and an answer that arrives only through history may wait until the app is opened, so reopening and hearing are not guaranteed. Accepted or uncertain work is never resent automatically.

**Routing and Live readers.** `라우팅 대화` and `Live 대화` sit at the top of the Phone and Watch lists as ordinary cards, above one divider. They are read-only and select, create, send or capture nothing. The first reads this account's registered routing session after checking its marker, and never creates one. The second shows only the transcript deltas the provider actually sent, including text shaped like `NO_REPLY`, starting with the first call on this version. It is stored privately on the Phone per account and kept through logout or access loss for that account's next sign-in; another account never sees it. The Watch keeps its own private copy of what it showed, per account, and shows it again without the Phone. A call has no size limit: everything it showed is saved, and a long call stays readable. A record that cannot be read shows as an error, a partly readable one says so, and a failed save is said alongside either.

[Manual Live profile context and stock dashboard replay (J79)](verification/J79.md)
