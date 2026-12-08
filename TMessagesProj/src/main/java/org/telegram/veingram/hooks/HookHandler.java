package org.telegram.veingram.hooks;

public interface HookHandler {
    void handle(HookEvent event) throws Exception;
}
