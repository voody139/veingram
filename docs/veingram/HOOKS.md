# Hooks: where each comes from

"Wired" means the client fires it from a real Telegram event today. A hook that is not wired can be registered but is
never called. Everything not in the first table is not wired.

| Hook | Source | Wired | Tested | Permission | Notes |
|---|---|---|---|---|---|
| onMessageReceived | `NotificationCenter.didReceiveNewMessages` (`VeingramEventBridge`) | yes | JVM only (dispatch path); not on a device | message.read | Async, on `veingram-hooks`. Data: account, dialogId, messageId, out, scheduled. No text yet. |
| onApplicationStart | `VeingramCore.init` (from `ApplicationLoader.postInitApplication`) | yes | no | app.lifecycle | Fired before the engine has started plugins, so plugins never see it. Built-in handlers only. |
| onApplicationResume | `LaunchActivity.onResume` | yes | no | app.lifecycle | The main activity's resume, not the whole app's. |
| onApplicationPause | `LaunchActivity.onPause` | yes | no | app.lifecycle | Same. |
| onApplicationShutdown | `LaunchActivity.onDestroy` | yes | no | app.lifecycle | The activity's destroy, not process shutdown; to be renamed or moved. |

Not wired yet (Stage 4/5): onChatOpen, onChatClose, onChatCreated, onChatSettingsChanged, onMessageDisplayed,
onMessageSelected, onMessageCopied, onMessageDeleted, onMessageEdited, onMessageForwarded, onMessageActionMenu,
onMessageSendRequested, and the media, notification, theme and UI hooks.
