package net.yudichev.jiotty.common.misc;

import net.yudichev.jiotty.common.rest.HttpResponseException;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

/// A failure meaning that an upstream has withdrawn the called operation from the called address, for every caller, so that a repeated call fails the
/// same way.
public final class UpstreamGoneException extends RuntimeException {
    /// @param message the failure's message, which must name the operation and the address that the upstream has withdrawn it from
    /// @param cause   the failure carrying the upstream's response, such as an [HttpResponseException] with status 410 or a redirection
    public UpstreamGoneException(String message, Throwable cause) {
        super(checkNotBlank(message), checkNotNull(cause));
    }

    private static String checkNotBlank(String message) {
        checkArgument(!checkNotNull(message).isBlank(), "message must not be blank");
        return message;
    }
}
