package net.yudichev.jiotty.common.security;

import static com.google.common.base.Preconditions.checkNotNull;

/// A failure of [EnvelopeEncryption#decrypt] caused by the envelope itself. The envelope is one of these:
///
/// - malformed;
/// - written under another master key;
/// - failing its authentication check, because its ciphertext or the associated data differ from those it was written with.
///
/// The message carries no part of the plaintext.
public final class UndecryptableEnvelopeException extends RuntimeException {
    public UndecryptableEnvelopeException(String message, Throwable cause) {
        super(checkNotNull(message), checkNotNull(cause));
    }

    public UndecryptableEnvelopeException(String message) {
        super(checkNotNull(message));
    }
}
