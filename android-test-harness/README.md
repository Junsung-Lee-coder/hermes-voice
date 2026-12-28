# Android test harness (not part of the shipped product)

The test sources are in this repository under `core/src/test`, `phone/src/test` and `watch/src/test`.

## What runs without this directory

`:core:test` is **self-sufficient**. `core/build.gradle.kts` already declares its test dependencies, so on a machine with JDK 17,
Gradle 8.13 and network access to `google()`/`mavenCentral()`:

```sh
gradle :core:test
```

runs the whole core test tree (pure JVM: orchestrator, clients over MockWebServer, Live logic, Markdown, diagnostics, ...).

`core/src/test/resources/j78-stock` holds six response bodies that a stock Hermes dashboard gave for a throwaway profile. Set
`J78_STOCK_FIXTURES` to a folder with the same file names to replay another capture.

Some core tests read the guides (`README.md`, `README.ko.md` and `LIVE.ko.md`) and app source files, so run them from a complete checkout.

## What needs this directory (Phone and Watch Robolectric tests)

`phone/src/test` and `watch/src/test` render the production Compose/Android classes under Robolectric. The product
`phone/build.gradle.kts` and `watch/build.gradle.kts` deliberately do not carry Robolectric/Compose-test/mockk dependencies (they would
not belong in the app). In a **scratch copy** of the repository, append the harness to those two files and put the import it needs on
their first line:

```sh
cat android-test-harness/phone.append.gradle.kts >> phone/build.gradle.kts
cat android-test-harness/watch.append.gradle.kts >> watch/build.gradle.kts
sed -i '1i import java.time.Duration' phone/build.gradle.kts watch/build.gradle.kts
mkdir -p ../robo-home         # Robolectric's android-all jars are fetched here (user.home is redirected to it)
gradle -I android-test-harness/paired-wires.init.gradle :phone:testDebugUnitTest :watch:testDebugUnitTest
```

* `sed -i` is the GNU form; with BSD/macOS `sed`, add the import line by hand.
* A scratch `local.properties` with `sdk.dir=` is needed (Android SDK platform 35, build-tools 35.0.0).
* The appended blocks only add test dependencies, `unitTests` options (resources, a 1 GB heap, the redirected `user.home`), a
  `ui-test-manifest` debug dependency and a timeout for each test task (3 hours for the Phone, 30 minutes for the Watch). `core` needs no append. They change no assertion, filter or product code.
* `paired-wires.init.gradle` gives each suite the bytes that the other app's real sender produced in the same run. It first runs the
  sending classes (`:watch:exportWires`, `:phone:exportWires`), saves the bytes under `build/paired-wires` and points `TEMP` of the test
  tasks at a fresh folder there. Without it, the tests that read those bytes fail.
* Build the APKs from a checkout without the appends.

## Instrumentation tests

`phone/src/androidTest` and `watch/src/androidTest` run on a device or emulator. The Compose tests that need a host activity are built with
`-Phv.uiFixture=true`, which installs a separate copy of the app. Some end-to-end voice tests (such as `J84LiveE2E` on the Phone and
`WatchPublicCueLabETest` on the Watch) read speech clips that are not in this repository, so they do not run from a plain checkout.

## Not covered by any of this

Physical-device gestures (long-press selection, link tap versus long-press on a real touch screen), TalkBack, Doze, real radios and
hardware are **NOT_RUN**; the Robolectric tests approximate touch input and say so.
