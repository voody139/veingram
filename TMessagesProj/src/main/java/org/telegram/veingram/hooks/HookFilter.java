package org.telegram.veingram.hooks;

/** Decides, before a handler runs, whether the event is one it asked for (a chat, a message type...). */
public interface HookFilter {
    boolean accepts(HookEvent event);
}
