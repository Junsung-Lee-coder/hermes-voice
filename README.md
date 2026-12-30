<div align="center">

<img src="docs/assets/readme-hero.svg" alt="Hermes Voice banner: a Watch connects to a Phone, which connects to a Hermes dashboard" width="860">

# Hermes Voice

**Talk to your Hermes dashboard by voice or text, from an Android Phone and a Wear OS Watch.**

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](LICENSE) ![Kotlin](https://img.shields.io/badge/Kotlin-1.9.22-7F52FF?logo=kotlin&logoColor=white) ![Android](https://img.shields.io/badge/Android-Phone-3DDC84?logo=android&logoColor=white) ![Wear OS](https://img.shields.io/badge/Wear%20OS-Watch-4285F4)

**English** · [한국어](README.ko.md)

[Features](#features) · [How it works](#how-it-works) · [Getting started](#getting-started) · [Live mode](#live-mode) · [Headset mode](#headset-mode) · [Build and test](#build-and-test)

</div>

Hermes Voice is an experimental Android app with a Wear OS companion. The Phone signs in to a compatible [Hermes](#what-the-dashboard-must-provide) dashboard and shows the conversations the app creates, plus existing Hermes sessions that were marked for it. The Watch records on the watch itself, reads those conversations and plays replies. It relies on the paired Phone to relay its requests and never connects to Hermes directly.

This source is Phone **version 103** (`0.1.78-live-dev`) and Watch **version 101** (`0.1.69-live-dev`).

## Features

- **Text chat** with Markdown, attachments (up to 6 per message, 10 MiB each) and paged history. Files in a conversation open in a viewer up to 16 MiB and can be saved up to 100 MiB.
- **Voice requests**: tap **Talk** on the Phone, or press and hold for one second on the Watch. Speech is transcribed and answers are spoken with the speech providers configured on your dashboard.
- **Live mode** (off by default): a real-time spoken conversation with GPT-Live on either device, which hands actual work to Hermes. See [Live mode](#live-mode).
- **Voice routing** (on by default): a voice request goes to the conversation selected when recording starts. With none selected, Hermes picks or creates one.
- **Sessions made elsewhere**: a session started in the terminal, Desktop or Discord shows up here once it is marked on the server. The optional `voice-share` plugin lets you mark it in chat. See [Sessions made elsewhere](#sessions-made-elsewhere).
- **Hands-free options** (off by default): a wake phrase, listening in the background, and later replies read aloud.
- **Private headset output** with recording controls on the headset (off by default). See [Headset mode](#headset-mode).
- **One place for settings**: the Phone holds the settings for both devices and syncs the Watch's to it. Theme and text size apply to the Phone.

## How it works

```text
Watch  ──Wear Data Layer──▶  Phone  ──HTTPS / WebSocket──▶  Hermes dashboard
(record, play, read)         (sign-in, conversations,        (STT, TTS, sessions,
                              voice routing)                  Live session setup)

In a Live call:  Phone or Watch  ──WebRTC audio──▶  OpenAI
```

Regular voice requests follow this path.

```text
Phone or Watch notes its own selected conversation when recording starts
  ├─ Selected → transcribe → acknowledge → recheck selection and access → submit to that conversation
  └─ No selection
       ├─ Automatic routing on  → transcribe → router → acknowledge → submit
       └─ Automatic routing off → ask the user to select a conversation
```

- The Phone authenticates with the dashboard and calls its APIs directly. Each conversation is a dashboard session. The Phone's local registry keeps its voice alias, its archived state and whether this app created it.
- The Watch reaches Hermes only through its paired Phone and stores no dashboard credentials.
- The router is a hidden Hermes session without tools. It uses the model Hermes assigns; the app sets no model, effort or tier for it.

### What the dashboard must provide

| For | Endpoints the app calls |
| --- | --- |
| Sign-in | `/auth/native/authorize`, `/auth/native/token`, `/auth/native/refresh` |
| Conversations | `/api/auth/ws-ticket` and the `/api/ws` gateway, `/api/sessions` with `created_source` on each session |
| Speech | `/api/audio/transcribe`, `/api/audio/speak` |
| Live mode | `/api/audio/voice-live/session` |
| Files | `/api/media`, `/api/files/read`, `/api/files/download` |

Speech uses the dashboard's configured speech-to-text and text-to-speech. If a provider is unavailable or misconfigured, voice requests can fail.

## Getting started

1. Install the Phone and Watch builds. Both must use the same application ID (`com.rumi.hermesvoice`) **and** the same signing key, or the Data Layer will not deliver between them. See [Build and test](#build-and-test).
2. Open the Phone app and enter your dashboard URL, for example `https://hermes.example.com/`. You can also enter a Hermes profile. Both can be changed later in **Settings**.
   - Use HTTPS. Plain HTTP is accepted only for loopback or Tailscale (`100.64.0.0/10`) addresses. URLs with embedded credentials are rejected.
3. Tap **Sign in**. The system browser opens the dashboard's own login page (a native-app flow with PKCE). The app never sees your password and has no embedded passwords or API keys.
4. On the list, tap **+** (New conversation). The same chat screen opens with no conversation yet. Send your first message there as text, without attachments: the routing session puts it in one of your conversations or creates a new one, names it and gives it a voice alias (lowercase letters, digits, `-` or `_`, up to 32 characters). Automatic voice routing uses these aliases.
5. Tap **Talk** on the Phone to start recording, and tap again (**Stop & send**) to send. On the Watch, press and hold still for one second anywhere on the main screen to start, then do the same again to stop and send. It is a toggle: releasing the press does not stop the recording.

On the Phone, swipe a conversation left to archive it. On the **Archived** list, swipe right to restore it.

## Voice and the Watch

- **A voice request.** The dashboard transcribes the recording. If a conversation was selected when recording started, the app checks the selection and account again after the acknowledgement step and submits the transcript there, marked with a leading `🎙`. If the selection changed or became unavailable, nothing is sent. With no selection and routing on, the hidden routing session picks or creates the conversation and prepares the request; a reply it cannot use sends nothing. With no selection and routing off, the app asks you to select a conversation.
- **When a request does not go through.** The Phone and the Watch say so. While Hermes is restarting or updating, the notice reads "Not sent: Hermes is restarting or updating. Say it again in a few minutes", and the app does not send that request later. "Acceptance uncertain" means the request may have arrived, so check the conversation instead of repeating it. The Watch shows both notices to the last word. A typed message that was not sent stays in the chat with **Retry**.
- **Which replies are spoken.** Voice requests have an acknowledgement and a final answer. **Play first response** and **Play middle responses** add earlier responses. Both are off by default and apply to typed messages too when you choose a playback device.
- **Where replies play.** On the Phone, open **Settings → Spoken replies → Voice playback device**. **Default** follows the latest accepted voice or Live request, including [Headset mode](#headset-mode). If your last message was typed, automatic playback stays silent until your next accepted voice request. **None** disables all speech, including Replay. **Phone** uses only the built-in speaker. **Watch** uses only a reachable Hermes Voice Watch. **Earphones** uses a connected personal headset, never a Bluetooth device that reports itself as a speaker. Under **Connected devices**, select a specific wired, USB or Bluetooth output by name. Choosing a device plays replies to both voice and typed messages there, including messages with attachments and clarification questions in New chat. If another Bluetooth device is active, switch Android’s audio output to the selected device. On Android 14 and later, **Change output** opens the system picker when available. If the chosen output is unavailable or ambiguous, the reply stays in chat and no other output plays it.
- **Watch reader.** Opening the Watch app shows your conversations. Swipe left to switch between the list and the selected conversation. In a conversation, swipe right or press Back to return to the list; on the list, either sends the app to the background. Switching between the list and a conversation, or selecting one, hangs up an active Watch Live call first; work it already handed over continues. The Watch keeps the messages it has shown and shows them again without the Phone, and older messages keep loading past 200. Very long messages are shortened there, with the rest on the Phone.
- **Wake phrase** (off by default, set on the Phone). **Listen on** chooses Off, Watch, Phone or Both. Both devices share the phrases; the default ones are Korean. A selected device listens for 5 seconds each time its app is opened. A hands-free request is sent after a pause of 2 seconds, adjustable from 0.5 to 10.
- **Listening with the app closed** (off by default). Each device has its own background standby switch, which needs an on-device speech recognizer and shows a notification with **Stop**. Standby listens for 5 seconds after the screen turns on. Separate switches allow listening with the screen off, or whenever the device is charging. The app must be opened once before Android admits the microphone.
- **Relaying in the background.** The Watch keeps a background session from the time you open its app, so replies can arrive; its microphone stays off unless standby is on. For the Phone to relay Watch requests while its own app is closed, turn on **Keep relaying for the Watch when this app is closed**.

## Live mode

**Phone Live** and **Watch Live** are separate switches in the Phone's Settings, both off by default. When enabled, Talk starts a real-time call. **Voice playback device** limits where Live can run. **Phone** allows only Phone Live, **Watch** allows only Watch Live and **None** disables both. Talk and wake phrases use ordinary requests on a device where Live is disabled. The saved switches stay unchanged. **Earphones** and named outputs require the selected device for Live on either device.

- **Conversation and work.** Live is told to answer small talk and simple questions itself and to hand work over. If a conversation was selected when the call started, work goes to that conversation. Otherwise the routing session reads the call's transcript, writes the request and picks or creates the conversation, or asks a question.
- **Audio path.** Phone calls use the Phone's connection. An ordinary Watch call uses the Watch's own WebRTC connection when the Watch is on Wi-Fi or LTE, while the Phone handles sign-in and session setup. When the Watch is online through the Phone's Bluetooth, or with a Phone headset or another selected external output, a Watch call runs through the Phone. A failed direct call never falls back to that relay.
- **After a call.** Hanging up closes the microphone and audio at once and does not cancel work already handed over. Within the **Follow for** window, the result follows **Voice playback device** and can open a new connection where Live is enabled. By default that connection plays the reply without a microphone; the setting **늦은 답변 재생 시 Live 마이크 켜기** (turn on the Live microphone for late replies) also opens the microphone.
- **Limits.** A call ends after the idle time you set (1 to 60 seconds, 10 by default) and after 30 minutes at most. Live sends audio to OpenAI and connection time can be billed. The provider key stays on the Hermes host.
- **Two read-only cards.** `라우팅 대화` (routing) and `Live 대화` (Live transcript) sit at the top of both lists. They show what the routing session decided and what was said in calls.

The [Live guide](LIVE.md) covers microphones, headsets, late replies, stored transcripts and the connection protocol.

## Headset mode

**Use headset** is in the Phone's Settings and is **off by default**. It applies when it is on and a personal audio output (wired, USB or Bluetooth headphones or a headset) is connected to the Phone. Bluetooth devices that report themselves as car audio, hands-free kits or watches do not count, but Android cannot always tell a headset from a speaker, so enable this only for a headset you intend to use privately. With earbuds, check that they are worn and connected first; the app does not check wear sensors.

While it applies:

- **Listening on a headset.** With **Default** and **Use headset** on, voice replies play only on the connected headset. Later replies also play there even with **Speak later replies** off. While your last message was typed, the headset stays silent too. A device you choose explicitly plays replies even with **Use headset** off. If the headset disconnects, playback stops without moving to a speaker. The text remains available. Notifications depend on Android settings.
- **Microphone.** Phone recordings use the headset's microphone when Android offers one. Otherwise they use the Phone's microphone, and the screen says so.
- **Headset buttons.** An accepted **PLAY** or **PAUSE** toggles the Phone's current recording: it starts one when idle, and stops and sends it while recording. With Phone Live on, it starts or ends a Live call. A press delivered twice counts once.
- **Cues.** One private ding marks the start of a recording and two mark its stop. A newly connected headset also gets one. They play only on the headset and are not part of the recorded request.
- **Watch recording continues independently.** The Watch can still record and submit its own requests. Its answers follow **Voice playback device**.

If the headset disconnects during a recording started with its button, that recording is discarded and not sent. A Phone recording started with **Talk** or the headset button is stopped and sent after 13 minutes. A wake-phrase recording on the Phone that passes about 13 minutes is discarded and not sent.

Whether buttons work with the screen off or the app in the background depends on Android admitting the microphone foreground service and on the device's power policy, and another media app can take over the media button. No specific headset model is promised.

## Sessions made elsewhere

Hermes keeps two labels on every session. `source` says which client the session is routed through now (`discord`, `tui`, `gui`, ...) and other clients can change it. `created_source` is written once when the session is created and is kept. The app never decides by `source`. It lists and uses a session in two cases:

- its `created_source` is `recorder-phone`, the app's **marker**; or
- the app created the conversation itself. Those are stored as `created_source=desktop`, a value other clients share, so the app also requires its own local record of having created it.

What follows from that:

- **Using a session made elsewhere.** With the optional [voice-share plugin](plugins/voice-share/README.md), type `/voice-share` in the chat to set the marker or `/voice-unshare` to remove it. If you have write access to the Hermes database, you can also set the session's `created_source` to `recorder-phone` by hand. The [marker guide](docs/created-source-marker.md) has the backup, commands, checks and rollback. On the next **Refresh** or launch the Phone adds the session with its existing history and gives it a voice alias made from its title. The app copies, renames and sends nothing for that, and changes neither `source` nor Discord routing. The Watch shows a session after the Phone has added it.
- **What the marker means.** It makes a session eligible; it does not mean this app created it. Setting it by hand replaces the record of where the session began, so do it only for sessions you mean to use here, and keep a backup. Do not mark scheduled-job, Kanban, sub-agent, routing or other internal sessions.
- **After a reinstall.** If the app's local record is gone, for example after its data was cleared, conversations it created are no longer listed until they are marked by hand.
- **Taking the marker off.** The next send or voice request to that session is refused and it leaves the list. Its alias and place are kept, and it returns when the marker does. A request that was already accepted is not cancelled.
- **Compression.** When Hermes compresses a conversation, the list shows its newest part. The app follows it only through the server's own compression link and reads the marker from the first (root) session, so mark that one. An ID selected before a compression is not moved automatically.
- **Limits.** At most 100 conversations are active; further marked sessions are counted and left out until one is archived. A session with an empty `created_source`, as on older servers, is not listed. The list says when reading the dashboard's sessions stopped early.
- **A session in use elsewhere.** Only one Hermes process can write to a session at a time. If the terminal or another Hermes runtime is using it, a typed message is refused with "This session is currently in use in the TUI or another Hermes runtime. Release or close it there and retry; nothing was sent." The text stays for retry. The app does not take the session over or resend by itself. A timeout while opening a session is reported as a timeout, not as in use. A message sent from this app does not guarantee a Discord broadcast.

The routing session is a hidden session titled `Hermes Voice interactive router`, with `#2`, `#3` and so on when that title is taken. The app creates it with no tools and recognizes it by its registered ID. A replaced router and its history are kept.

## Later replies

**Speak later replies** is off by default and stays off on a restored or transferred install. With **Default**, turn it on to hear later replies in the same conversation after a voice request has been answered, for example when a task finishes. If you choose a playback device, later replies to voice and typed messages play there even with both **Speak later replies** and **Use headset** off. Routing agent alerts and results of work delegated in Live use the same playback setting. **Follow for** sets the window for later replies and Live returns, from 1 minute to 3 days, with a default of 30 minutes.

With **Default**, a typed message also silences replies to earlier voice requests. They stay as text with a notification. See the [Live guide](LIVE.md#after-a-typed-message).

<details>
<summary>How later replies are played</summary>

- **Order and limits.** One later reply is prepared or played at a time, in arrival order: per followed request one being prepared or played plus 4 waiting, and at most 8 in all. Additional replies stay in the conversation as text.
- **Where it plays.** Later replies follow **Voice playback device**. With **Default**, a newer accepted voice or Live request can move the reply to that device, through Live if enabled there. It waits while a voice request is in flight and while something records on the device it will play on. It does **not** wait for the other device: a reply may play on the Watch while the Phone records, or the other way around.
- **Start bound.** A reply may only **begin within 10 minutes of its arrival**, once the speaker is free and the target's microphone is not in use. If it cannot start in time, the text stays in the conversation.
- **No total time limit.** After it begins, a reply is **not cut by
  a total time**. A long reply is split into pieces that are synthesized and played one after another. A failure, a disconnect or Stop ends it.
- **Power.** Each unit of speaking one piece asks Android to keep the CPU awake for at most 7 minutes 5 seconds, renewed per piece, and releases it when the unit ends. Waiting for the server to generate a piece's speech holds no CPU, microphone or audio focus.
- **When it is lost.** Nothing that arrives after the follow time is spoken. If the dashboard connection drops, or Android ends the Phone app's process, speech that was still waiting is lost; the text stays in the conversation. A reply to something sent from another Hermes client to the same conversation can also be spoken.
- **When it stops.** Sending another message to that conversation from this app ends the previous follow. Stop on the background relay or background listening ends every follow and waiting reply. With **Default**, turning off **Speak later replies** also ends them.

</details>

## Data and diagnostics

- **Sign-in.** The token is stored with an Android Keystore key, excluded from backup and device transfer, and bound to one dashboard URL and profile. **Sign out** forgets it; your conversations stay on the dashboard.
- **Messages.** Each device keeps the messages it received until you delete them: **Manage saved chats** in the Phone's Settings has one button for the Phone and one for the Watch. Neither changes the dashboard or removes Live transcripts.
- **Share diagnostics.** Each device keeps technical events for 24 hours, at most 256. They contain no audio, message text or names, and nothing is sent unless you tap **Share diagnostics…** and choose where.
- **Field trace.** Debug builds also keep device, audio route, playback and Live setup events for up to seven days, about 4 MB per device, without speech or message text. The trace never leaves the device on its own. To read the newest part over USB debugging:

```sh
adb exec-out run-as com.rumi.hermesvoice cat no_backup/field-trace/trace-0.jsonl
```

## Build and test

| Item | Version |
| --- | --- |
| App | Phone `versionCode` 103, `0.1.78-live-dev`; Watch `versionCode` 101, `0.1.69-live-dev` |
| JDK | 17 |
| Kotlin | 1.9.22 |
| Android Gradle Plugin | 8.13.2 |
| Gradle | 8.13, installed separately (**no Gradle wrapper**) |
| Android SDK | Platform 35 (`compileSdk` and `targetSdk` 35) |
| `minSdk` | Phone 29, Watch 30 |
| WebRTC | `io.github.webrtc-sdk:android:144.7559.15` |

Point Gradle at your Android SDK with `ANDROID_HOME` or an untracked `local.properties` containing `sdk.dir=...`. Then build both debug APKs:

```sh
gradle --no-daemon :phone:assembleDebug :watch:assembleDebug
```

Both are signed with your local debug keystore. They must use the same one for the Watch link to work. Plugins and dependencies resolve from Google Maven, Maven Central and the Gradle Plugin Portal.

Run the core tests with Gradle:

```sh
gradle :core:test
```

To check that `:core` compiles without Gradle or the Android SDK, use `scripts/core-jvm-check.sh`. It needs `java`, `curl`, `python3` and `sha256sum`, and it checks the pinned library jars by SHA-256.

```sh
# First run: FETCH=1 downloads kotlinc 1.9.22 and the pinned jars into the tools directory.
HERMES_VOICE_TOOLS="$HOME/.cache/hermes-voice-tools" FETCH=1 COMPILE_ONLY=1 bash scripts/core-jvm-check.sh

# Later runs reuse the tools directory. Optional environment variables:
#   HERMES_VOICE_WORK=<dir>  build output directory (default: a new temporary directory)
#   TMPDIR=<dir>             temporary directory for the compiler and JVM
HERMES_VOICE_TOOLS="$HOME/.cache/hermes-voice-tools" COMPILE_ONLY=1 bash scripts/core-jvm-check.sh
```

The Phone and Watch UI tests run under Robolectric and need extra test dependencies. See [android-test-harness/README.md](android-test-harness/README.md).

Two Gradle properties change debug builds. Both are off unless you pass them:

| Property | Effect |
| --- | --- |
| `-Phv.uiFixture=true` | Builds a separately installed copy (application ID suffix `.uifixture`) for UI instrumentation tests |
| `-Phv.liveProfileContext=true` | Adds short excerpts of the profile's `SOUL.md`, `USER.md` and `MEMORY.md` and recent chat messages to the context of Live calls you start |

## Repository structure

| Path | Contents |
| --- | --- |
| `core/` | Pure Kotlin/JVM library and its tests: sign-in, dashboard clients, sessions, chat, voice and Live logic, settings, Phone↔Watch contract |
| `phone/` | Android app (Jetpack Compose): sign-in, conversations, chat, voice, Live, settings, headset controls, Watch bridge. Has its own Android tests |
| `watch/` | Wear OS app (Compose for Wear OS): conversation reader, voice, Live, optional wake phrase, playback. Has its own Android tests |
| `android-shared/` | Android code compiled into both apps: reply notifications and the debug field trace |
| `plugins/voice-share/` | Optional Hermes plugin for sharing conversations with Hermes Voice |
| `scripts/` | `core-jvm-check.sh`, the Gradle-free core compile check |
| `android-test-harness/` | Test-only Gradle additions for the Robolectric tests |
| `docs/` | [Marker guide](docs/created-source-marker.md) for server administrators, and README artwork |
| `verification/` | Records of three earlier snapshots (`versionCode` 16, 19 and 20): source manifests and test-overlay patches |

## Known limitations

- Development (debug) builds: no release signing or minification is configured.
- The Watch needs a paired Phone that runs this app. The Wear Data Layer needs Google Play services on both devices.
- Wake-phrase listening uses each device's platform speech recognizer, window after window. It is not a dedicated low-power hotword engine. Android may stop background listening, and battery use has not been measured.
- Background listening and relaying start from the open app, and they stop after a force stop, a permission change or a device restart.
- The hands-free ending of a recording is based on loudness, not on understanding speech.
- With older gateways that send no per-request ID, replies are matched to requests by order.
- Hermes server-initiated requests, such as tool approvals, are not answered.
- Actual device behavior (screen off, Doze, hardware headsets, battery cost) has not been verified for every device.

## License

[MIT](LICENSE). Copyright (c) 2026 Junsung-Lee-coder. The bundled WebRTC library has its own [license](phone/src/main/assets/WEBRTC-LICENSE.txt).
