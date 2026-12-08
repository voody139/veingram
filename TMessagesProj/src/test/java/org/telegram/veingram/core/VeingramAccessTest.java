package org.telegram.veingram.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VeingramAccessTest {

    @Test
    public void onlyTheDeveloperIdPasses() {
        assertTrue(VeingramAccess.isDeveloperId(8729626438L));
        assertFalse(VeingramAccess.isDeveloperId(0));
        assertFalse(VeingramAccess.isDeveloperId(8729626437L));
        // an int-truncated copy of the id must not match
        assertFalse(VeingramAccess.isDeveloperId((int) 8729626438L));
    }

    @Test
    public void anyDeveloperLooksThroughAllAccounts() {
        assertTrue(VeingramAccess.anyDeveloper(new long[]{0, 123, 8729626438L, 0}));
        assertFalse(VeingramAccess.anyDeveloper(new long[]{0, 123, 456, 0}));
        assertFalse(VeingramAccess.anyDeveloper(new long[0]));
        assertFalse(VeingramAccess.anyDeveloper(null));
    }
}
