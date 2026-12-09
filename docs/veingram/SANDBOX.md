# Veingram plugin sandbox

How a plugin's JavaScript is kept apart from the client, what each layer guarantees, and what it does not.

## Layers

0. **Ids.** Plugin ids are `[a-z0-9._-]`; `veingram.*` and `org.telegram.*` are reserved. The built-in owner is
   `veingram:builtin`, which no plugin id can equal. Plugin files live under `plugins/p/<id>/`.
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
| Frame size | 256 KB | `Frame.MAX_FRAME_BYTES`, checked on both sides |
| One Binder transaction | 32 KB (frames travel in pieces: a one-way call takes room in the receiver's async Binder buffer) | `FrameChunks` |
| Plugin entry script | 80 000 characters | `PluginSession.MAX_ENTRY_CHARS` |
| Host calls per request | 500 | `RemoteRuntime.Limits` |
| Host calls per second | 4 000 | `RemoteRuntime.Limits` |
| Host work added to a request's deadline | 2 s in total, then the request times out | `RemoteRuntime.Limits` |
| Hook handlers per plugin | 64, ids not reused | `PluginSession.MAX_HOOKS` |
| Menu entries per plugin | 32 | `UiRegistry` |
| Log lines kept | 200 × 2000 chars, levels debug/info/warn/error | `PluginSession` |
| Observer events queued | 1 000, then dropped and counted | `VeingramCore` |
| Unread frames from the sandbox | 64 | `RemoteRuntime.Limits` |
| Script call deadline | 200 ms (handlers), 1 s (load) | `PluginSession.Config` |
| Grace past the deadline | 500 ms, then the process is killed | `RemoteRuntime.Limits` |
| Bind timeout | 10 s | `AndroidRuntimeFactory` |
| Sandbox create timeout | 5 s | `RemoteRuntime.Limits` |

Anything malformed, unexpected, over a limit or late ends the connection: `IVeingramSandbox.kill()` (the process ends
itself, even with its script thread stuck), then `unbindService` (the system takes down an isolated process nobody
binds). The session fails, every hook and menu entry it registered is removed (its own, by registration handle, so a
newer session of the same plugin is not touched), and `PluginEngine` restarts it: at most 3 times in 10 minutes for
failures during its calls, at most 10 times for a process that ended between calls (usually the system reclaiming
memory). A process that ends between calls is noticed when it ends, not at the next call.

## Threads

- Observer hooks are dispatched on `veingram-hooks`, never on the UI thread (`VeingramCore`, `VeingramEventBridge`).
- Cancellable, transform and UI-extension hooks run on the caller's thread and none is wired yet. Each plugin handler
  can take up to ~700 ms plus host time, so their call sites (Stage 5) must not be on the UI thread.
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
