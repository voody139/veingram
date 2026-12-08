package org.telegram.veingram.engine;

/** `major.minor.patch`, digits only, no leading zeros beyond a single 0. */
public final class SemVer {

    private SemVer() {
    }

    public static int[] parse(String version) {
        if (version == null || version.length() > 32) {
            return null;
        }
        String[] parts = version.split("\\.", -1);
        if (parts.length != 3) {
            return null;
        }
        int[] result = new int[3];
        for (int i = 0; i < 3; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 9 || (p.length() > 1 && p.charAt(0) == '0')) {
                return null;
            }
            for (int c = 0; c < p.length(); c++) {
                if (p.charAt(c) < '0' || p.charAt(c) > '9') {
                    return null;
                }
            }
            result[i] = Integer.parseInt(p);
        }
        return result;
    }

    public static boolean isValid(String version) {
        return parse(version) != null;
    }

    /** Both arguments must be valid versions. */
    public static int compare(String a, String b) {
        int[] x = parse(a);
        int[] y = parse(b);
        if (x == null || y == null) {
            throw new IllegalArgumentException("not a version: " + (x == null ? a : b));
        }
        for (int i = 0; i < 3; i++) {
            if (x[i] != y[i]) {
                return Integer.compare(x[i], y[i]);
            }
        }
        return 0;
    }
}
