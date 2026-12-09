package org.telegram.veingram.hooks;

import org.telegram.messenger.MessageObject;
import org.telegram.messenger.NotificationCenter;
import org.telegram.messenger.UserConfig;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Executor;

/**
 * Turns Telegram's own events into hook events without touching the classes that post them. Handlers get ids and
 * flags, not MessageObject or TLRPC objects.
 *
 * Wired so far: didReceiveNewMessages (onMessageReceived). The rest of the table in the plan follows with their hooks.
 */
public final class VeingramEventBridge implements NotificationCenter.NotificationCenterDelegate {

    private final HookRegistry registry;
    private final Executor executor;

    private VeingramEventBridge(HookRegistry registry, Executor executor) {
        this.registry = registry;
        this.executor = executor;
    }

    /**
     * NotificationCenter posts on the UI thread; the handlers (plugin handlers are a round trip to a sandbox process)
     * run on `executor`, so the UI never waits for them.
     */
    public static void attach(HookRegistry registry, Executor executor) {
        VeingramEventBridge bridge = new VeingramEventBridge(registry, executor);
        for (int a = 0; a < UserConfig.MAX_ACCOUNT_COUNT; a++) {
            NotificationCenter.getInstance(a).addObserver(bridge, NotificationCenter.didReceiveNewMessages);
        }
    }

    @Override
    public void didReceivedNotification(int id, int account, Object... args) {
        if (id == NotificationCenter.didReceiveNewMessages) {
            onNewMessages(account, args);
        }
    }

    private void onNewMessages(int account, Object[] args) {
        // Never throws into NotificationCenter: an unexpected shape of Telegram's arguments only skips the hook.
        if (!registry.hasHandlers(HookType.MESSAGE_RECEIVED) || args.length < 4 || !(args[0] instanceof Long)
                || !(args[1] instanceof ArrayList) || !(args[2] instanceof Boolean)) {
            return;
        }
        long dialogId = (Long) args[0];
        boolean scheduled = (Boolean) args[2];
        for (Object item : (ArrayList<?>) args[1]) {
            if (!(item instanceof MessageObject)) {
                continue;
            }
            MessageObject message = (MessageObject) item;
            Map<String, Object> data = new HashMap<>();
            data.put("account", account);
            data.put("dialogId", dialogId);
            data.put("messageId", message.getId());
            data.put("out", message.isOutOwner());
            data.put("scheduled", scheduled);
            registry.dispatchAsync(new HookEvent(HookType.MESSAGE_RECEIVED, data), executor);
        }
    }
}
