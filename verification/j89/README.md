# J89 Live startup context over HTTP: source snapshot

This snapshot contains the Phone, Wear OS Watch and core source and tests for Phone `0.1.64-live-dev` and Watch `0.1.57-live-dev` (version code `89`). The source matches the archive with SHA-256 `4f50d3da5c340d74704434f579544da1c13ec6cd7d671515af3f5b035ebe4f0e`. It follows the J88 snapshot (`snapshot/j88-live-wake-delegation-e0b5ea7f`).

## Latest changes (v88 to v89)

- Live startup context over plain HTTP as well as HTTPS, with the existing login: Live starts read `SOUL.md` through the stock profiles API and `USER.md` and `MEMORY.md` through the stock file API, and add bounded excerpts to the start POST history. Enabled in debug builds with `-Phv.liveProfileContext=true`.
- Wake-word and manual starts from the Phone and the Watch carry the documents. At the POST a wake start waits at most 250 ms and a manual start at most 1,000 ms for the read; documents completed by then are sent. The last good documents are remembered in memory per login for 24 hours; for the default profile they are sent after a scope check.
- The selected chat history is sent independently of the profile result.
- A `startup_context` diagnostic line reports, without content, whether each document and the chat history were injected, their sizes, the history counts and the reason. Error fallbacks add only the exception class name.
- A token refresh during a profile read saves the rotated pair exactly as the ordinary refresh does.
- Routing: the last user line is no longer repeated before delegated text, the phase sentence is corrected, and the reader shows decision kinds and destinations.

## Files

- `source-manifest.json`: the archive SHA-256, the base commit, and the size and SHA-256 of every published and excluded member.

The archive's six lab request fixtures (`fixtures/*.json`) and four androidTest PCM audio cues are not included. The lab instrumentation tests that read these cues need them supplied separately.

## Verified checks

- Host tests on this source: core 445 (1 skipped), Watch 45, focused Phone 10 and Watch 6, and the flag-off Phone startup-context suite (26, with the 24 flag-on cases skipped): 0 failures. Phone Robolectric 339 (1 skipped) with 1 failure, `LiveResumeFenceR204RoboTest.unchangedNavigationResumesAndIntentionalManualBindingIsNotNavigationFenced`, which also fails on the J88 source.
- A host test against an isolated stock dashboard with a public test profile over plain HTTP: Phone-origin and Watch-origin start POSTs carried `SOUL.md`, `USER.md`, `MEMORY.md` and two selected chat rows and were accepted by the fixture (HTTP 200).
- Emulator tests against a real server over plain HTTP: a Phone wake start and a manual start carried all three documents (the wake start also four selected chat rows), and a Watch Direct wake start carried all three. Spoken delegation result, Live and ordinary-turn end-to-end runs passed. Wake + work request and wake + small talk passed on the preceding build, which differs only by the admission-check fix and its tests.

This publication contains source and its manifest, not APKs, signing keys or device logs.
