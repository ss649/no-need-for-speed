package com.verifier.typestate;

/**
 * Thrown when an external {@code --spec} file has syntax errors, references
 * unknown classes/methods/globals, or has out-of-range argument placeholders.
 */
public final class InvalidSpecException extends RuntimeException {

    public InvalidSpecException(String message) {
        super(message);
    }
}
