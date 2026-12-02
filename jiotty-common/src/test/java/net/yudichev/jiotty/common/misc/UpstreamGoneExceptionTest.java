package net.yudichev.jiotty.common.misc;

import net.yudichev.jiotty.common.rest.HttpResponseException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static net.yudichev.jiotty.common.rest.HttpStatuses.GONE_410;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class UpstreamGoneExceptionTest {
    private static final HttpResponseException CAUSE = new HttpResponseException(GONE_410, "moved");

    @Test
    void carriesItsMessageAndCause() {
        var exception = new UpstreamGoneException("list products withdrawn from api.example", CAUSE);

        assertThat(exception).hasMessage("list products withdrawn from api.example").hasCause(CAUSE);
    }

    // the test constructs the exception only to see its constructor reject the message
    @SuppressWarnings("ThrowableNotThrown")
    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void blankMessage_isRejected(String message) {
        assertThatThrownBy(() -> new UpstreamGoneException(message, CAUSE)).isInstanceOf(IllegalArgumentException.class);
    }
}
