package net.hydra.core;

/**
 * A refusal the caller can act on, carrying enough classification to answer HTTP correctly.
 *
 * <p>Kinds map onto the panel's expectations: {@code NOT_FOUND} → 404, {@code CONFLICT} / a
 * refused power action → 409 or 400, {@code INVALID} → 422, {@code FAILED} → 500. Throwing a
 * bare {@link RuntimeException} would force every caller to guess, which is how a broken core
 * ends up answering "500" for "you asked for a port that is already taken".
 */
public final class CoreException extends Exception {

    public enum Kind {
        NOT_FOUND,
        CONFLICT,
        INVALID,
        FAILED
    }

    private final Kind kind;

    public CoreException(Kind kind, String message) {
        super(message);
        this.kind = kind;
    }

    public CoreException(Kind kind, String message, Throwable cause) {
        super(message, cause);
        this.kind = kind;
    }

    public Kind kind() {
        return kind;
    }
}