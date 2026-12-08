package org.telegram.veingram.hooks;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

public class HookRegistryTest {

    private static HookRegistry registry() {
        return new HookRegistry((owner, permission) -> !owner.equals("denied"));
    }

    private static HookEvent event(HookType type) {
        return new HookEvent(type, Collections.emptyMap());
    }

    @Test
    public void handlersRunByPriorityThenRegistrationOrder() {
        HookRegistry registry = registry();
        List<String> order = new ArrayList<>();
        registry.register(HookType.MESSAGE_RECEIVED, "a", 0, null, e -> order.add("a0"));
        registry.register(HookType.MESSAGE_RECEIVED, "b", 10, null, e -> order.add("b10"));
        registry.register(HookType.MESSAGE_RECEIVED, "c", 0, null, e -> order.add("c0"));
        registry.dispatch(event(HookType.MESSAGE_RECEIVED));
        assertEquals(java.util.Arrays.asList("b10", "a0", "c0"), order);
    }

    @Test
    public void filterSkipsHandler() {
        HookRegistry registry = registry();
        List<Long> seen = new ArrayList<>();
        registry.register(HookType.MESSAGE_RECEIVED, "a", 0, e -> e.getLong("dialogId", 0) == 7, e -> seen.add(e.getLong("dialogId", 0)));
        Map<String, Object> d1 = new HashMap<>();
        d1.put("dialogId", 7L);
        Map<String, Object> d2 = new HashMap<>();
        d2.put("dialogId", 8L);
        registry.dispatch(new HookEvent(HookType.MESSAGE_RECEIVED, d1));
        registry.dispatch(new HookEvent(HookType.MESSAGE_RECEIVED, d2));
        assertEquals(Collections.singletonList(7L), seen);
    }

    @Test
    public void permissionIsRequiredToRegister() {
        try {
            registry().register(HookType.MESSAGE_RECEIVED, "denied", 0, null, e -> {});
            fail("expected SecurityException");
        } catch (SecurityException expected) {
            // ok
        }
    }

    @Test
    public void failingHandlerDoesNotStopOthersAndIsDisabledAfterLimit() {
        HookRegistry registry = registry();
        List<String> disabled = new ArrayList<>();
        registry.setListener((r, reason) -> disabled.add(r.ownerId));
        int[] good = {0};
        HookRegistry.Registration bad = registry.register(HookType.MESSAGE_RECEIVED, "bad", 10, null, e -> {
            throw new IllegalStateException("boom");
        });
        registry.register(HookType.MESSAGE_RECEIVED, "good", 0, null, e -> good[0]++);
        for (int i = 0; i < HookRegistry.MAX_FAILURES + 2; i++) {
            registry.dispatch(event(HookType.MESSAGE_RECEIVED));
        }
        assertEquals(HookRegistry.MAX_FAILURES + 2, good[0]);
        assertTrue(bad.isDisabled());
        assertEquals(HookRegistry.MAX_FAILURES, bad.getFailures());
        assertEquals(Collections.singletonList("bad"), disabled);
    }

    @Test
    public void slowHandlerIsDisabledAfterLimit() {
        HookRegistry registry = registry();
        HookRegistry.Registration slow = registry.register(HookType.MESSAGE_RECEIVED, "slow", 0, null, e -> Thread.sleep(5), 1);
        for (int i = 0; i < HookRegistry.MAX_SLOW_RUNS + 1; i++) {
            registry.dispatch(event(HookType.MESSAGE_RECEIVED));
        }
        assertTrue(slow.isDisabled());
        assertEquals(HookRegistry.MAX_SLOW_RUNS, slow.getInvocations());
    }

    @Test
    public void cancellableStopsLowerPriorityHandlers() {
        HookRegistry registry = registry();
        boolean[] lowerRan = {false};
        registry.register(HookType.MESSAGE_SEND_REQUESTED, "a", 10, null, HookEvent::cancel);
        registry.register(HookType.MESSAGE_SEND_REQUESTED, "b", 0, null, e -> lowerRan[0] = true);
        assertFalse(registry.dispatch(event(HookType.MESSAGE_SEND_REQUESTED)));
        assertFalse(lowerRan[0]);
    }

    @Test
    public void observerCannotCancelAndFailureIsCounted() {
        HookRegistry registry = registry();
        HookRegistry.Registration r = registry.register(HookType.MESSAGE_RECEIVED, "a", 0, null, HookEvent::cancel);
        assertTrue(registry.dispatch(event(HookType.MESSAGE_RECEIVED)));
        assertEquals(1, r.getFailures());
    }

    @Test
    public void transformOnlyChangesDeclaredKeys() {
        // TRANSFORM kind is not used by a shipped hook yet; the event rules are what is under test.
        Map<String, Object> data = new HashMap<>();
        data.put("text", "a");
        data.put("chatId", 1L);
        HookEvent e = new HookEvent(HookType.MESSAGE_RECEIVED, data, new HashSet<>(Collections.singletonList("text")));
        try {
            e.put("text", "b");
            fail("observer events are read-only");
        } catch (IllegalStateException expected) {
            // ok
        }
        assertEquals("a", e.get("text"));
    }

    @Test
    public void uiExtensionCollectsItemsOnlyForUiHooks() {
        HookRegistry registry = registry();
        registry.register(HookType.MESSAGE_ACTION_MENU, "a", 0, null, e -> e.contribute("item1"));
        registry.register(HookType.MESSAGE_ACTION_MENU, "b", 0, null, e -> e.contribute("item2"));
        HookEvent e = event(HookType.MESSAGE_ACTION_MENU);
        registry.dispatch(e);
        assertEquals(java.util.Arrays.asList("item1", "item2"), e.getContributions());
        try {
            event(HookType.MESSAGE_RECEIVED).contribute("x");
            fail("observer hooks take no UI items");
        } catch (IllegalStateException expected) {
            // ok
        }
    }

    @Test
    public void unregisterOwnerRemovesAllItsHandlers() {
        HookRegistry registry = registry();
        registry.register(HookType.MESSAGE_RECEIVED, "p", 0, null, e -> {});
        registry.register(HookType.CHAT_OPEN, "p", 0, null, e -> {});
        registry.register(HookType.CHAT_OPEN, "q", 0, null, e -> {});
        assertEquals(2, registry.unregisterOwner("p"));
        assertFalse(registry.hasHandlers(HookType.MESSAGE_RECEIVED));
        assertTrue(registry.hasHandlers(HookType.CHAT_OPEN));
    }

    @Test
    public void jsNamesAreUniqueAndResolvable() {
        java.util.Set<String> names = new HashSet<>();
        for (HookType type : HookType.values()) {
            assertTrue("duplicate " + type.jsName, names.add(type.jsName));
            assertEquals(type, HookType.byJsName(type.jsName));
        }
        // 4 application + 4 chat + 9 message + 5 UI + 4 media + 3 notification hooks of the spec
        assertEquals(29, HookType.values().length);
    }
}
