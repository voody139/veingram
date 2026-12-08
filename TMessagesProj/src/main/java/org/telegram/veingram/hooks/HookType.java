package org.telegram.veingram.hooks;

/**
 * Every extension point of the client. A hook's kind fixes what its handlers may do; its permission is what the owner
 * of a handler (a plugin, or the built-in code) must hold to register one.
 */
public enum HookType {
    // Application
    APPLICATION_START("onApplicationStart", HookKind.OBSERVER, "app.lifecycle"),
    APPLICATION_RESUME("onApplicationResume", HookKind.OBSERVER, "app.lifecycle"),
    APPLICATION_PAUSE("onApplicationPause", HookKind.OBSERVER, "app.lifecycle"),
    APPLICATION_SHUTDOWN("onApplicationShutdown", HookKind.OBSERVER, "app.lifecycle"),

    // Chat
    CHAT_OPEN("onChatOpen", HookKind.OBSERVER, "chat.events"),
    CHAT_CLOSE("onChatClose", HookKind.OBSERVER, "chat.events"),
    CHAT_CREATED("onChatCreated", HookKind.OBSERVER, "chat.events"),
    CHAT_SETTINGS_CHANGED("onChatSettingsChanged", HookKind.OBSERVER, "chat.events"),

    // Message
    MESSAGE_RECEIVED("onMessageReceived", HookKind.OBSERVER, "message.read"),
    MESSAGE_DISPLAYED("onMessageDisplayed", HookKind.OBSERVER, "message.read"),
    MESSAGE_SELECTED("onMessageSelected", HookKind.OBSERVER, "message.read"),
    MESSAGE_COPIED("onMessageCopied", HookKind.OBSERVER, "message.read"),
    MESSAGE_DELETED("onMessageDeleted", HookKind.OBSERVER, "message.read"),
    MESSAGE_EDITED("onMessageEdited", HookKind.OBSERVER, "message.read"),
    MESSAGE_FORWARDED("onMessageForwarded", HookKind.OBSERVER, "message.read"),
    MESSAGE_ACTION_MENU("onMessageActionMenu", HookKind.UI_EXTENSION, "ui.menu"),
    MESSAGE_SEND_REQUESTED("onMessageSendRequested", HookKind.CANCELLABLE, "message.send.intercept"),

    // UI
    MAIN_MENU_CREATE("onMainMenuCreate", HookKind.UI_EXTENSION, "ui.menu"),
    CHAT_MENU_CREATE("onChatMenuCreate", HookKind.UI_EXTENSION, "ui.menu"),
    PROFILE_MENU_CREATE("onProfileMenuCreate", HookKind.UI_EXTENSION, "ui.menu"),
    SETTINGS_MENU_CREATE("onSettingsMenuCreate", HookKind.UI_EXTENSION, "ui.menu"),
    TOOLBAR_CREATE("onToolbarCreate", HookKind.UI_EXTENSION, "ui.toolbar"),

    // Media
    MEDIA_OPEN("onMediaOpen", HookKind.OBSERVER, "media.events"),
    MEDIA_DOWNLOAD_REQUESTED("onMediaDownloadRequested", HookKind.CANCELLABLE, "media.download.intercept"),
    MEDIA_DOWNLOAD_COMPLETED("onMediaDownloadCompleted", HookKind.OBSERVER, "media.events"),
    FILE_SELECTED("onFileSelected", HookKind.OBSERVER, "media.events"),

    // Notifications
    NOTIFICATION_RECEIVED("onNotificationReceived", HookKind.OBSERVER, "notification.events"),
    NOTIFICATION_DISPLAYED("onNotificationDisplayed", HookKind.OBSERVER, "notification.events"),
    NOTIFICATION_ACTION("onNotificationAction", HookKind.OBSERVER, "notification.events");

    public final String jsName;
    public final HookKind kind;
    public final String permission;

    HookType(String jsName, HookKind kind, String permission) {
        this.jsName = jsName;
        this.kind = kind;
        this.permission = permission;
    }

    public static HookType byJsName(String name) {
        for (HookType type : values()) {
            if (type.jsName.equals(name)) {
                return type;
            }
        }
        return null;
    }
}
