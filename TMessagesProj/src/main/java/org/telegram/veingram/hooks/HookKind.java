package org.telegram.veingram.hooks;

/** How a hook's handlers may influence the client. */
public enum HookKind {
    /** Notification only: handlers cannot change anything. */
    OBSERVER,
    /** Handlers may replace values of the keys the event declares as mutable. */
    TRANSFORM,
    /** Handlers may cancel the action; the action must be one the client allows to be cancelled. */
    CANCELLABLE,
    /** Handlers contribute UI items (menu entries, toolbar actions); they never touch views directly. */
    UI_EXTENSION
}
