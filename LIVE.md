# Live guide

**English** · [한국어](LIVE.ko.md) · [Back to the README](README.md#live-mode)

Live mode is a real-time spoken conversation with GPT-Live on the Phone or the Watch. Live talks with you; actual work is handed to your Hermes conversations. Your dashboard must provide the Live session endpoint, `/api/audio/voice-live/session`. A ChatGPT sign-in on the Hermes host is enough for it; an OpenAI API key is not required.

## Turning Live on

**Phone Live** and **Watch Live** in the Phone's Settings are saved separately, and both are off by default. Turning one on, or restoring the settings, starts no call and no microphone.

While either is on, a service with a visible notification keeps the app receiving replies. It starts no call, provider audio or microphone by itself. Turning Live off ends only that role; wake-phrase listening and the relay, if you turned them on, continue.

A recording that started with Live off is still transcribed and answered in the ordinary way. Changing the mode never sends a request again.

## Starting and ending a call

- **Phone.** **Talk** starts the call, and **End Live** in the same place ends it. Next to it the app shows **Connecting…**, then **Listening** with a short vibration when you can speak, or **Muted**.
- **Watch.** The usual one-second press starts and ends the call. The Watch vibrates when you can speak.
- **Headset button and wake phrase.** Both can start a call when the current permissions allow it.
- **Greeting.** When you start a call with Talk, the Watch press or a headset button, Live is asked to say a short greeting in Korean and wait. Wake-phrase calls and automatic late replies skip it. The model may leave the greeting out or change it, and one spoken before the audio is ready may not be heard. The greeting takes the same path as other Live audio: on an ordinary Watch call the Watch's own WebRTC connection plays it on the Watch, and on a relayed Watch call the Phone relay plays it on the Watch or the selected private output.
- **One call at a time.** While a Watch call with its microphone is running, Talk on the Phone does not end it and says "Watch Live is active; end it on Watch before starting Phone audio". If a late reply is playing without a microphone on the same device, the first Talk ends it and the next one starts a call. Such playback on the other device does not block Talk.
- **Moving around on the Watch.** Switching between the list and a conversation, or selecting one, hangs up the call first. A swipe that changes nothing, or sending the app to the background, does not.

## Handing work to Hermes

Live is told to answer small talk, brainstorming and simple questions itself and to delegate work. What it actually does is up to the model.

**With a conversation selected when the call starts**, that conversation is the destination for the whole call. Your current words go there as the request, without the routing session. If the app cannot verify the conversation, nothing is sent.

**With none selected**, each delegation goes to the routing session. The app gives it the call's transcript with its speakers, the work already handed over and your current conversations, all as data. The routing session answers in one of four ways:

| Answer | What the app does |
| --- | --- |
| A conversation and a request | Checks that the conversation is still available and sends that request to it once |
| A new conversation and a request | Creates the conversation once and sends the request, unless the call already belongs to a conversation |
| A question | Has Live ask you; your answer is delegated again |
| No work | Sends nothing and has Live answer directly |

- The call's transcript is passed to the conversation as separate context, not as part of the request.
- You do not have to say a title or use a set sentence. Follow-ups, a "yes" and corrections are for the routing session to interpret; the app does not judge the meaning of your words.
- A malformed or empty answer, an unlisted destination or no answer sends nothing, and Live asks you again. If you keep talking while the routing session reads, it reads the latest words, up to three times in all; after that Live asks you to confirm.
- The routing session is a model. It can word a request badly or pick the wrong conversation, and the app cannot tell.
- Once a call has a conversation, it stays with it. To use another one, end the call and start again. Work delegated while earlier work is still running is answered as already in progress.
- Live hears separately that a conversation accepted the request and what the result was. Being chosen by the routing session does not count as accepted.

If the conversation list cannot be read, the call goes on as conversation only and nothing is submitted. If the list is too long for Live's context, Live gets a shortened list that says so, while routing uses all of it. If even that does not fit, the call does not start; shorter titles help.

**Wake phrase and request in one breath.** The recognized sentence becomes part of the call's starting context, and the app has it classified once. Live answers small talk; work goes to Hermes and Live tells you when it was accepted and what came back. With a conversation selected, work goes only there. If you say only the wake phrase, the call waits for you to speak.

## Replies after a call

Hanging up, the idle time or the 30-minute limit closes the microphone and the audio at once. Work that was already delegated continues: routing finishes, the request is sent once, and the result can come back.

- **Where and how long.** Results follow **Voice playback device** within the **Follow for** window (1 minute to 3 days, 30 minutes by default). With **Default**, a new connection delivers results if Live is on for the device of your latest accepted voice or Live request. Otherwise **Speak later replies** or the headset setting applies. A device you choose plays results even with both switches off. Requests that could not be submitted appear as text and an alert.
- **Later replies in the same conversation** come back the same way. The app does not try to tell which task they answer.
- **Without a microphone by default.** The new connection only plays the reply. The Phone setting **늦은 답변 재생 시 Live 마이크 켜기** (turn on the Live microphone for late replies) also opens the microphone, so you can answer, under the current permission and private-audio rules. If Android refuses the microphone, the reply plays without it. Turning the setting off during playback closes only the microphone. The setting starts nothing by itself and does not affect calls you start.
- **Calls that reopen.** A call that ended by itself with no work outstanding can also reopen for a new final answer in its conversation. A call you hung up without delegating anything stays closed. A call you started yourself is never interrupted: earlier results wait until it ends.
- **If it is not spoken.** When Live cannot reopen, or the call ends without speaking the reply, the text stays in the conversation. There is no playback warning. A reply that Live never confirmed receiving may be offered again, with at most two automatic connections.
- **Told once.** Each message is told once, on one device, even if both devices sent work to that conversation. Two messages with the same words are both told. A completion that carries no ID at all cannot be matched to the history, so it may be told twice.
- **Unfinished work.** Work that ended in an error or was interrupted is told as unfinished. If a result cannot be tied to its request, Live says so instead of guessing.

What stops it: turning Live off for that device, changing **Use headset** under **Default**, signing out or changing accounts while routing is still deciding discards the decision, and the app reports that the request was not submitted. Back, Settings, opening another conversation, the Stop of the relay or standby, and turning off **Speak later replies** do not cancel delegated work. Work that was accepted, or may have been, is never sent again automatically.

If Android ends the app, results it had not yet offered are restored for the same account. A request that was still being routed at that moment is reported as unknown.

## After a typed message

With **Phone**, **Watch**, **Earphones** or a named device, replies to typed messages, later replies and Live work results play on the chosen output. If a Live call is following the same conversation, it reads the reply once. With no such call, the reply still plays even when Live is enabled. **None** keeps speech off.

With **Default**, while the last message sent was typed, replies stay in text and notifications. They do not play automatically or open Live, including replies to earlier voice requests.

- Drafts and messages that were certainly not sent do not change this. While it is unclear whether a message was sent, automatic audio waits, and the message is not sent again.
- The next accepted voice request allows new replies again. Replies already left as text are not read out later.
- Replies recovered from history after a disconnect or restart are notifications only.
- This applies to the current sign-in on the Phone and paired Watch. Replies to messages sent from another client can be spoken as later replies in a followed conversation.

## Time limits

| Limit | Value |
| --- | --- |
| Idle time before a call ends | **Live idle**: 1 to 60 seconds, 10 by default. Set it on the Phone and tap **Apply**; it syncs to the Watch |
| One call | 30 minutes, setup included |
| Connecting | 3 minutes for the audio connection, 4 minutes for the whole setup |
| Wake phrase with a request | The idle end waits up to 150 seconds; classifying the request may take 45 |
| Call reopened for a reply | The idle end waits up to 30 seconds while the app reads the history |
| Contact lost between Watch and Phone | The call's audio closes after about 5 seconds |

The idle time starts when the Live session is running. Your speech and Live's speech count as activity. Waiting silently for Hermes does not.

## Microphone and audio output

Live uses the microphone of the device that plays the call: the Watch's for the Watch speaker, the Phone's for Phone output.

- **Headset microphone.** With **Use headset** on and a private headset connected to the Phone, Live uses the headset's microphone when Android offers it and the actual recording route is confirmed. A Bluetooth output alone does not count as a microphone. If Android offers no headset input, the call uses the original device's microphone and says so.
- **If the headset input cannot be confirmed**, a Phone call does not start, and a Watch call goes back to the Watch's microphone. A Watch call never switches to the Phone's built-in microphone.
- **A Watch call with the Phone's headset microphone** first needs confirmation that the Watch is not recording, plus the Phone's microphone permission and Android's admission. Other Watch calls need no microphone permission on the Phone.
- **Ordinary Watch calls** run on the Watch's own WebRTC connection when the Watch is on Wi-Fi or LTE. The Phone keeps the sign-in and asks for the session, and Phone Live may be off.
- **Watch calls over the Phone's Bluetooth, or with a private output or headset,** use the paired Wear channel for the Watch's sound and the Phone's network for the provider. A call never changes from one path to the other, and a failed call is not replaced by separate text-to-speech.
- **Private output stays private.** With **Use headset** applied, Live plays only through the confirmed headset and is not copied to the Watch. No speech is played until a silent check has confirmed the route. If the headset is lost, its audio stops and does not move to a speaker.
- **Lost input.** If the headset microphone in use disconnects, input stops and you start again with Talk. A headset connected during a call is used from the next Talk.
- **Other apps.** A short interruption by another app pauses Live and it resumes afterwards. If another app takes the audio for good, the call ends.

## Routing and Live cards

`라우팅 대화` (routing) and `Live 대화` (Live transcript) sit above the divider at the top of both conversation lists. They are read-only: opening one creates, sends and records nothing. On the Watch, opening one also clears the selected conversation.

- **`라우팅 대화`** reads the routing session registered for this dashboard and profile: the transcripts it was given and what it decided. If there is none, the card says so and creates nothing. Replaced routing sessions are not shown.
- **`Live 대화`** shows only what the provider actually transcribed, yours and Live's. Startup instructions, conversation lists and work progress are not in it. Text that looks like `NO_REPLY` is shown as received.
- **Storage.** The Phone keeps this record per account, outside backups. It survives sign-out for that account's next sign-in, and other accounts never see it. The Watch keeps its own copy of what it showed. A call has no size limit. If the app ends suddenly, up to about 0.4 seconds of text can be missing. A record that cannot be read is shown as an error, and a partly readable one says so. **Delete chat messages…** does not remove it.

## What carries over to the next call

So that a new call can pick up where you left off, the Phone keeps the latest Live text and passes it to the next call you start as history.

- It holds at most 24 messages, 8,192 bytes of text and 24 hours. Older messages are dropped whole.
- It is kept apart by server, account, profile, sign-in and selected conversation. Signing out deletes it. It is excluded from backup and device transfer and contains no audio or credentials.
- It is context only. It never counts as a new request, a confirmation or a chosen conversation, and it never opens a call by itself.
- If it cannot be read, the call starts without it. Automatic late replies neither use it nor add to it.

With a conversation selected, Live also gets a limited excerpt of its recent visible messages, without tool or internal rows. Opening a call does not mark a conversation as read.

## Privacy and billing

- Live audio goes to OpenAI over WebRTC: from the Watch on an ordinary Watch call, from the Phone on Phone calls and relayed Watch calls.
- Connection time can be billed, including silence, mute and connections that reopen for late replies. If the final usage is not confirmed at the end of a call, the app says it is unconfirmed.
- The ChatGPT sign-in or API key that opens the call stays on the Hermes host. It is not in the Phone app or on the Watch.
- Which of them a call uses is set on the host, in `voice.gpt_live.auth`. If Hermes reports that it moved a call to an API key or to Nous credits, the app says so once the call starts.
- Excerpts of the profile's `SOUL.md`, `USER.md` and `MEMORY.md` are not sent, unless you build a debug version with `-Phv.liveProfileContext=true`.

## Limits

- Android can refuse the background service or the microphone, or stop the app. A late reply may then wait until you open the app, so reopening and hearing it are not guaranteed.
- A receipt from Live means the text was delivered to the provider, not that you heard it.
- Connections, microphones, speakers, echo cancellation, headsets, Watch transfer and background behavior depend on your devices and network. Check them on your own devices.
- An error or interruption in Live does not mean that Hermes work was cancelled.

## Connection protocol

<details>
<summary>How the app talks to the provider</summary>

- **Two dialects.** The `protocol` field of the response that creates the call decides. Hermes sends `frameless_bidi` for a ChatGPT subscription call, and the app uses FRAMELESS; any other value means the public API dialect (PUBLIC). Older Hermes versions do not send the field: then `session.model`, `auth_fallback` or `release_id` means PUBLIC, and a response with only a session ID means FRAMELESS. If the provider rejects an event type during a PUBLIC call and names `session.context.append` as supported, the app switches that call to FRAMELESS and sends unacknowledged context again.
- **FRAMELESS channels.** Instructions and progress go to `commentary`; answers and notices to be spoken go to `speakable`. Answers to a provider delegation use `delegation.context.append`. Answers to a wake request and call-wide context use `session.context.append`. Receipts are matched in sending order for each event type. A missing receipt does not end the call.
- **Wake requests.** The single classification described above applies to FRAMELESS. In PUBLIC, the app waits for the provider's own delegation.
- **Greeting.** The instruction to greet is part of the call's startup input, if it fits whole. In FRAMELESS the app also sends the ready sentence once, when the audio is ready and nobody has spoken.
- **Results during a call.** In FRAMELESS, if no speech starts within 5.5 seconds after a delegated result was acknowledged, the app sends the result once more as call-wide `speakable` context. A result Live has already started to read is not sent again.
- **Late reports.** If no matching speech starts within 5.5 seconds after a late report was acknowledged, the app sends one instruction to read it exactly: `session.instructions.append` in PUBLIC, `session.context.append` on `commentary` in FRAMELESS. Each piece is at most 480 bytes of UTF-8.
- **When a report counts as told.** When the provider's output transcript matches it, or when actual output is detected in an automatic call that plays nothing else.

</details>

## Diagnostics

If a session cannot be created, the app's diagnostics record the kind of failure, the HTTP status if there is one, timing and connectivity, never the error message or the response body. A failed Phone call is not retried. A Watch call refreshes an expired sign-in and tries once more.

Phone calls also record audio route and focus events (`live_audio_step`, `live_audio_signal`, `live_audio_end`) without audio, text, identifiers or device names. Relayed Watch calls record packet counts and timing the same way: `live_relay_end`, `live_relay_up` and `live_relay_down` on the Phone, `live_relay_capture`, `live_relay_nonzero` and `live_relay_sent` on the Watch. Use **Share diagnostics…** in the Phone's Settings to export them, or read the file on a debug build:

```sh
adb exec-out run-as com.rumi.hermesvoice cat no_backup/diag-journal/hv-diag-journal.json
```

The file covers the last 24 hours, up to 256 events.
