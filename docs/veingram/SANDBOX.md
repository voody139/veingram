# Veingram plugin sandbox

How a plugin's JavaScript is kept apart from the client, what each layer guarantees, and what it does not.

## Layers

1. **QuickJS runtime** (`jni/veingram`, Telegram's QuickJS fork). No `std`/`os` modules, no timers, no WebAssembly,
   no `SharedArrayBuffer`/`Atomics`. The only way out is the host function the prelude hides behind the frozen `vg`
   object. Per-call deadline (interrupt handler), memory and stack limits. A timeout or out-of-memory kills the runtime.
2. **Isolated process** (`VeingramSandboxService`, `android:isolatedProcess="true"`). A throwaway uid with no
   permissions: no network (no INTERNET group), no access to the app's files, databases, accounts or settings. The
   client does not start there (`ApplicationLoader` returns early in a sandbox process). One plugin per process.
3. **Host bridge in the app** (`PluginSession`, `RemoteRuntime`). Every privileged operation is checked against
   `PermissionTable` in the app process before it runs. The sandbox holds no data and no permission; it can only ask.

## IPC

`IVeingramSandbox` / `IVeingramHost` (AIDL, `oneway`). Only `byte[]` crosses: no `Bundle` or `Parcelable`, so the app
never unparcels a class chosen by the untrusted process. Each `byte[]` is one `Frame`:

| Limit | Value | Where |
|---|---|---|
| Frame size | 256 KB (the Binder buffer is 1 MB per process) | `Frame.MAX_FRAME_BYTES`, checked on both sides |
| Plugin entry script | 80 000 characters | `PluginSession.MAX_ENTRY_CHARS` |
| Host calls per request | 500 | `RemoteRuntime.Limits` |
| Host calls per second | 4 000 | `RemoteRuntime.Limits` |
| Unread frames from the sandbox | 64 | `RemoteRuntime.Limits` |
| Script call deadline | 200 ms (handlers), 1 s (load) | `PluginSession.Config` |
| Grace past the deadline | 500 ms, then the process is killed | `RemoteRuntime.Limits` |
| Bind timeout | 10 s | `AndroidRuntimeFactory` |
| Sandbox create timeout | 5 s | `RemoteRuntime.Limits` |

Anything malformed, unexpected, over a limit or late ends the connection: `IVeingramSandbox.kill()` (the process ends
itself, even with its script thread stuck), then `unbindService` (the system takes down an isolated process nobody
binds). The session fails, every hook and menu entry it registered is removed, and `PluginEngine` restarts it at most
3 times in 10 minutes before disabling it.

## Threads

- Observer hooks are dispatched on `veingram-hooks`, never on the UI thread (`VeingramCore`, `VeingramEventBridge`).
- Engine work (install, enable, sandbox start) runs on `veingram-engine`. `AndroidRuntimeFactory` refuses the UI thread.
- A request is synchronous for its calling thread, which also serves the script's host calls.

## Android versions

| Android | Processes |
|---|---|
| 10+ (API 29+) | `bindIsolatedService` with an instance name: one process per plugin, up to 16 |
| 6 to 9 (API 23 to 28) | four declared `Slot` services, one process each: at most 4 plugins run at once |

The engine uses `java.io` only (`java.nio.file` is API 26+), and no `Map`/`Collection` default methods.

## What this does not give

- **No seccomp filter.** Unlike Telegram's widget engine, the sandbox does not install one. Native code that escaped
  QuickJS could make any system call the isolated uid may.
- **Before Android 10 an isolated process can read world-readable paths** (Telegram's widget engine notes the same).
  The plugin runtime has no file API; this matters only after a QuickJS escape.
- **A compromised sandbox can make any host call its plugin is granted**, at any moment of a request. Permission checks
  bound what that is; nothing more.
- **The memory limit is QuickJS's.** The process itself has the system's per-process limits only.
- **Not verified on a device.** No Android SDK/NDK in the development environment: the service, the AIDL and the
  manifest are type-checked against API stubs only (see STATUS.md).
