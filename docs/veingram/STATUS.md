# Veingram status (branch veingram/stage-1-hooks)

## IMPLEMENTED and TESTED (JVM and host native, real QuickJS)

- Hook registry: kinds, priorities, filters, permission check at registration, failure/slow-run auto-disable.
- Packages: manifest, zip limits, path safety, ECDSA P-256 signatures, installer with staging, rollback, dependencies,
  conflicts, registry recovery. java.io only (API 23+).
- QuickJS runtime: limits, deadlines, uncatchable stop, no OS/file/network API (151 native checks under ASan+UBSan).
- Plugin session: prelude/`vg` API, host bridge with per-call permission checks, storage quotas, declarative menus.
- Sandbox protocol: strict frames, size, rate and time limits, hard kill of a hung or misbehaving sandbox. Tested across a
  real process boundary (a child JVM running the same SandboxServer as the Android service, over pipes): start, stop,
  script timeout, crash while idle, crash during a call, hung process, garbage frames, host-call flood, oversized
  messages, recovery in a fresh process.
- PluginEngine: install disabled, grant subset of the manifest, persistence across restarts, update with automatic
  rollback, permission drift on update, dependencies, conflicts, storage separation, uninstall cleanup, crash restart
  (3 in 10 min, then disabled), a sandbox killed between calls restarted at once, a start that killed the app twice
  is not retried, tampered signature refused, reserved ids refused.
- Fixes from an independent review: reserved ids / built-in owner, per-plugin hook cap, log level allow-list,
  per-target menu permissions, per-session clean-up, prompt detection of idle deaths, bounded hook queue, 32 KB Binder
  pieces, host-time cap, robust binding teardown.

## IMPLEMENTED, NOT VERIFIED (no Android SDK/NDK here)

Type-checked against hand-written Android API stubs (javac): no Android build, no device run.

- `VeingramSandboxService` (isolated, Slot0-3 for API 23-28), `SandboxConnection`, `AndroidRuntimeFactory`, AIDL
  `IVeingramSandbox`/`IVeingramHost`, manifest entries, `ApplicationLoader` guard for the sandbox process.
- `VeingramCore` using PluginEngine + PermissionTable, engine switch (`plugin_engine` pref), async hook dispatch.
- `jni/CMakeLists.txt` includes `veingram/veingram.cmake`; `build.gradle` builds target `veingram_js`.
- ProGuard keep rules for the JNI callbacks.

## BLOCKED

- Android build (assemble, lint, R8), instrumentation tests on a device/emulator: no Android SDK, NDK or platform jars,
  and Maven is not reachable from this environment.
- 32-bit and ARM compilation of the native runtime: no NDK and no 32-bit system headers.

## To verify on a machine with the SDK

```
git submodule update --init TMessagesProj/jni/veingram/quickjs
# Android Studio or: sdkmanager "platforms;android-36" "ndk;27.2.12479018" "cmake;3.22.1"
./gradlew :TMessagesProj_App:assembleAfatDebug
adb install -r TMessagesProj_App/build/outputs/apk/afat/debug/*.apk
adb shell ps -A | grep vgsandbox     # one process per enabled plugin
```

Then on the device: enable a test plugin, `adb shell kill -9 <sandbox pid>` and check that it restarts (at most 3 times),
turn the Plugin Engine switch off and check that no `vgsandbox` process is left and the client works.
