package org.telegram.veingram.hooks;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Registration and dispatch of hook handlers. No Android types here, so it runs in plain JVM tests.
 *
 * Handlers run on the calling thread, highest priority first (ties in registration order). One that throws, or that
 * keeps going past its time budget, is counted; past the limits the handler is switched off and the listener told.
 * A budget here measures a handler after it returns, it cannot interrupt one: code that may not return (a plugin's
 * JavaScript) runs in the isolated runtime with its own interruption, and reaches this registry through a handler that
 * waits with a timeout.
 */
public final class HookRegistry {

    public interface PermissionChecker {
        boolean has(String ownerId, String permission);
    }

    public interface Listener {
        void onHandlerDisabled(Registration registration, String reason);
    }

    public interface Log {
        void d(String message);
        void e(String message, Throwable error);
    }

    public static final int MAX_FAILURES = 5;
    public static final int MAX_SLOW_RUNS = 3;
    public static final long DEFAULT_BUDGET_MS = 50;

    /** One registered handler, and what the developer tools show about it. */
    public static final class Registration {
        public final long id;
        public final HookType type;
        public final String ownerId;
        public final int priority;
        private final HookFilter filter;
        private final HookHandler handler;
        private final long budgetNanos;
        private final HookRegistry registry;

        private volatile boolean disabled;
        private volatile String disabledReason;
        private final AtomicInteger failures = new AtomicInteger();
        private final AtomicInteger slowRuns = new AtomicInteger();
        private final AtomicLong invocations = new AtomicLong();
        private final AtomicLong totalNanos = new AtomicLong();
        private final AtomicLong maxNanos = new AtomicLong();

        private Registration(HookRegistry registry, long id, HookType type, String ownerId, int priority, HookFilter filter,
                HookHandler handler, long budgetMs) {
            this.registry = registry;
            this.id = id;
            this.type = type;
            this.ownerId = ownerId;
            this.priority = priority;
            this.filter = filter;
            this.handler = handler;
            this.budgetNanos = budgetMs * 1_000_000L;
        }

        public boolean isDisabled() {
            return disabled;
        }

        public String getDisabledReason() {
            return disabledReason;
        }

        public int getFailures() {
            return failures.get();
        }

        public int getSlowRuns() {
            return slowRuns.get();
        }

        public long getInvocations() {
            return invocations.get();
        }

        public long getTotalNanos() {
            return totalNanos.get();
        }

        public long getMaxNanos() {
            return maxNanos.get();
        }

        public void unregister() {
            registry.remove(this);
        }
    }

    private final EnumMap<HookType, CopyOnWriteArrayList<Registration>> handlers = new EnumMap<>(HookType.class);
    private final AtomicLong nextId = new AtomicLong(1);
    private final PermissionChecker permissions;
    private volatile Listener listener;
    private volatile Log log;

    private static final Comparator<Registration> ORDER = (a, b) -> {
        if (a.priority != b.priority) {
            return Integer.compare(b.priority, a.priority);
        }
        return Long.compare(a.id, b.id);
    };

    public HookRegistry(PermissionChecker permissions) {
        this.permissions = permissions;
        for (HookType type : HookType.values()) {
            handlers.put(type, new CopyOnWriteArrayList<>());
        }
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void setLog(Log log) {
        this.log = log;
    }

    /** @throws SecurityException the owner does not hold the permission the hook requires. */
    public Registration register(HookType type, String ownerId, int priority, HookFilter filter, HookHandler handler) {
        return register(type, ownerId, priority, filter, handler, DEFAULT_BUDGET_MS);
    }

    public Registration register(HookType type, String ownerId, int priority, HookFilter filter, HookHandler handler,
            long budgetMs) {
        if (type == null || ownerId == null || handler == null) {
            throw new IllegalArgumentException("type, ownerId and handler are required");
        }
        if (!permissions.has(ownerId, type.permission)) {
            throw new SecurityException(ownerId + " does not hold '" + type.permission + "' required by " + type.jsName);
        }
        Registration registration = new Registration(this, nextId.getAndIncrement(), type, ownerId, priority, filter, handler,
                budgetMs);
        CopyOnWriteArrayList<Registration> list = handlers.get(type);
        synchronized (list) {
            list.add(registration);
            List<Registration> sorted = new ArrayList<>(list);
            Collections.sort(sorted, ORDER);
            list.clear();
            list.addAll(sorted);
        }
        return registration;
    }

    private void remove(Registration registration) {
        handlers.get(registration.type).remove(registration);
    }

    /** Removes everything an owner registered (a plugin being disabled or unloaded). */
    public int unregisterOwner(String ownerId) {
        int removed = 0;
        for (CopyOnWriteArrayList<Registration> list : handlers.values()) {
            for (Registration registration : list) {
                if (registration.ownerId.equals(ownerId) && list.remove(registration)) {
                    removed++;
                }
            }
        }
        return removed;
    }

    /** Cheap check for call sites, so that an event is only built when something listens. */
    public boolean hasHandlers(HookType type) {
        for (Registration registration : handlers.get(type)) {
            if (!registration.disabled) {
                return true;
            }
        }
        return false;
    }

    public List<Registration> getRegistrations(HookType type) {
        return Collections.unmodifiableList(new ArrayList<>(handlers.get(type)));
    }

    public List<Registration> getAllRegistrations() {
        List<Registration> all = new ArrayList<>();
        for (CopyOnWriteArrayList<Registration> list : handlers.values()) {
            all.addAll(list);
        }
        return all;
    }

    /**
     * Runs the hook's handlers on the calling thread. Returns false when a CANCELLABLE hook was cancelled; true
     * otherwise. A failing handler never stops the ones after it and never reaches the caller.
     */
    public boolean dispatch(HookEvent event) {
        boolean cancellable = event.type.kind == HookKind.CANCELLABLE;
        for (Registration registration : handlers.get(event.type)) {
            if (registration.disabled) {
                continue;
            }
            run(registration, event);
            if (cancellable && event.isCancelled()) {
                return false;
            }
        }
        return true;
    }

    /** Observer events only: the handlers run on `executor`, so that the caller does not wait for them. */
    public void dispatchAsync(HookEvent event, Executor executor) {
        if (event.type.kind != HookKind.OBSERVER) {
            throw new IllegalArgumentException(event.type.jsName + " is " + event.type.kind + ": it is dispatched in place");
        }
        if (!hasHandlers(event.type)) {
            return;
        }
        executor.execute(() -> dispatch(event));
    }

    private void run(Registration registration, HookEvent event) {
        if (registration.filter != null) {
            try {
                if (!registration.filter.accepts(event)) {
                    return;
                }
            } catch (Throwable error) {
                fail(registration, "filter threw", error);
                return;
            }
        }
        long start = System.nanoTime();
        try {
            registration.handler.handle(event);
        } catch (Throwable error) {
            fail(registration, "handler threw", error);
        } finally {
            long elapsed = System.nanoTime() - start;
            registration.invocations.incrementAndGet();
            registration.totalNanos.addAndGet(elapsed);
            long max;
            while (elapsed > (max = registration.maxNanos.get()) && !registration.maxNanos.compareAndSet(max, elapsed)) {
                // retry
            }
            if (elapsed > registration.budgetNanos && registration.slowRuns.incrementAndGet() >= MAX_SLOW_RUNS) {
                disable(registration, "over its time budget " + MAX_SLOW_RUNS + " times");
            }
        }
    }

    private void fail(Registration registration, String what, Throwable error) {
        Log l = log;
        if (l != null) {
            l.e(registration.type.jsName + " / " + registration.ownerId + ": " + what, error);
        }
        if (registration.failures.incrementAndGet() >= MAX_FAILURES) {
            disable(registration, "failed " + MAX_FAILURES + " times");
        }
    }

    private void disable(Registration registration, String reason) {
        if (registration.disabled) {
            return;
        }
        registration.disabled = true;
        registration.disabledReason = reason;
        Log l = log;
        if (l != null) {
            l.d(registration.type.jsName + " / " + registration.ownerId + " disabled: " + reason);
        }
        Listener ls = listener;
        if (ls != null) {
            ls.onHandlerDisabled(registration, reason);
        }
    }
}
