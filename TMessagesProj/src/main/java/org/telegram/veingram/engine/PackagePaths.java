package org.telegram.veingram.engine;

/** What a path inside a package may look like: relative, forward slashes, no way out of the plugin's directory. */
public final class PackagePaths {

    public static final int MAX_PATH_LENGTH = 200;

    private PackagePaths() {
    }

    public static boolean isSafe(String path) {
        if (path == null || path.isEmpty() || path.length() > MAX_PATH_LENGTH) {
            return false;
        }
        if (path.charAt(0) == '/' || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0 || path.indexOf('\0') >= 0) {
            return false;
        }
        for (String segment : path.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }
}
