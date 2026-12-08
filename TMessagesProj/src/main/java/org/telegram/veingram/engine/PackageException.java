package org.telegram.veingram.engine;

/** Why a package was refused or an operation on installed plugins failed. */
public final class PackageException extends Exception {

    public enum Code {
        INVALID_ZIP, UNSAFE_PATH, TOO_LARGE, TOO_MANY_ENTRIES, DUPLICATE_ENTRY,
        MISSING_MANIFEST, INVALID_MANIFEST, MISSING_ENTRY,
        SIGNATURE_INVALID, UNSIGNED_NOT_ALLOWED,
        API_UNSUPPORTED, HOST_TOO_OLD, DEPENDENCY_MISSING, CONFLICT,
        ALREADY_INSTALLED, DOWNGRADE, NOT_INSTALLED, HAS_DEPENDENTS, NO_PREVIOUS_VERSION, IO
    }

    public final Code code;

    public PackageException(Code code, String message) {
        super(message);
        this.code = code;
    }

    public PackageException(Code code, String message, Throwable cause) {
        super(message, cause);
        this.code = code;
    }
}
