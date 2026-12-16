# J88 Live wake and delegation: source snapshot

This snapshot contains the Phone, Wear OS Watch and core source, tests and documents for Phone `0.1.63-live-dev` and Watch `0.1.56-live-dev` (version code `88`). The source matches the archive with SHA-256 `e0b5ea7f73d4961604435b1f06d0543339a5e6cc010a26ea746c68ae88680bb9`.

## Latest changes (v85 to v88)

- Frameless Live: the app classifies the recognized wake request. For work it sends commentary context, a short spoken acknowledgement and later the standalone result; for small talk it sends one speakable seed.
- Skip the small-talk resend when the provider has already answered.
- Always send the exact delegation result with `delegation.context.append`, with a 5.5 s standalone fallback. Settle without resending when the history projection was voiced within 5.5 s of its acknowledgement.
- Watch Direct forwards the provider's assistant `turn.created` identity (role and id only) to the Phone.

## Files

- `source-manifest.json`: the archive SHA-256, the base commit, the size and SHA-256 of every published and excluded member, and the base blob and mode of each removed file.

The archive's six lab request fixtures (`fixtures/*.json`) and four androidTest PCM audio cues are not included. The lab instrumentation tests that read these cues need them supplied separately.

## Verified checks

- Host tests on this source: core 374 (1 skipped), Phone 141 and Watch 25, plus focused Phone 10 and Watch 6; 0 failures. A core run of the same source including `WatchDirectLiveR42Test` passed 377 tests (1 skipped).
- Emulator tests against a real server with isolated public test material passed: Phone wake + work request, wake + small talk, spoken delegation result, Live and ordinary-turn end-to-end runs, and the Watch emulator Live regression.
- The APKs built from this source are installed on a Phone and a Watch with app data kept. Real-device behavior verification is pending.

This publication contains source and its manifest, not APKs, signing keys or device logs.
