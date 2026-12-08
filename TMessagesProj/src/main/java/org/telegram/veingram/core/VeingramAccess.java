package org.telegram.veingram.core;

/**
 * Who may use Veingram's developer features (Developer Mode, local installs of unsigned packages, the hook and runtime
 * inspectors): the Telegram account with the developer's id, and no one else.
 *
 * This is a gate in the client, not a security boundary: whoever builds or patches their own APK can remove it. What
 * keeps unsigned or foreign code out of other users' clients is the package signature check (SignatureVerifier), which
 * does not depend on this class.
 */
public final class VeingramAccess {

    /** @voodynn */
    public static final long DEVELOPER_ID = 8729626438L;

    private VeingramAccess() {
    }

    public static boolean isDeveloperId(long userId) {
        return userId == DEVELOPER_ID;
    }

    /** True when any of the signed-in accounts (0 for none) is the developer's. */
    public static boolean anyDeveloper(long[] clientUserIds) {
        if (clientUserIds == null) {
            return false;
        }
        for (long id : clientUserIds) {
            if (isDeveloperId(id)) {
                return true;
            }
        }
        return false;
    }
}
