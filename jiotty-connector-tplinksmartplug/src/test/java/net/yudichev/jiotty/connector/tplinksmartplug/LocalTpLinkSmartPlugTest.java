package net.yudichev.jiotty.connector.tplinksmartplug;

import net.yudichev.jiotty.appliance.PowerCommand;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.backoff.RecordingRetryableOperationExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;

import static java.nio.charset.StandardCharsets.UTF_8;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static org.assertj.core.api.Assertions.assertThat;

class LocalTpLinkSmartPlugTest {
    private final ProgrammableClock clock = new ProgrammableClock();
    private final RecordingRetryableOperationExecutor retryableOperationExecutor = new RecordingRetryableOperationExecutor();
    /// Accepts the connections that the plug's client opens, in place of a plug.
    private ServerSocket server;
    private LocalTpLinkSmartPlug plug;

    @BeforeEach
    void setUp() throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        server = new ServerSocket(0, 0, loopback);
        server.setSoTimeout(10_000);
        plug = new LocalTpLinkSmartPlug("plug", loopback.getHostAddress(), server.getLocalPort(), retryableOperationExecutor, clock);
        plug.start();
    }

    @AfterEach
    void tearDown() {
        if (plug != null) {
            plug.stop();
        }
        closeIfNotNull(server);
    }

    @ParameterizedTest
    @CsvSource({"ON, 1", "OFF, 0"})
    void execute_sendsTheEncodedStateToThePlug(PowerCommand command, int expectedState) throws IOException {
        CompletableFuture<?> result = plug.execute(command);
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO);
        try (Socket connection = server.accept()) {
            assertThat(decode(connection.getInputStream().readAllBytes()))
                    .isEqualTo("{\"system\":{\"set_relay_state\":{\"state\":" + expectedState + "}}}");
        }
        assertThat(retryableOperationExecutor.operationNames()).containsExactly("execute " + command + " for plug plug");
    }

    @Test
    void execute_thePlugRefusesTheConnection_fails() {
        closeIfNotNull(server);

        CompletableFuture<?> result = plug.execute(PowerCommand.ON);
        clock.tick();

        assertThat(result).isCompletedExceptionally();
    }

    @Test
    void execute_afterStop_returnsAFutureThatNeverCompletes() {
        plug.stop();

        CompletableFuture<?> result = plug.execute(PowerCommand.ON);
        clock.tick();

        assertThat(result).isNotDone();
        assertThat(retryableOperationExecutor.operationNames()).isEmpty();
    }

    /// Decodes a packet of the plug's protocol. The packet holds a four-byte length and then the encoded text. The first byte of the text is XORed with 171,
    /// and each later byte is XORed with the preceding encoded byte.
    private static String decode(byte[] packet) {
        ByteBuffer buffer = ByteBuffer.wrap(packet);
        var text = new byte[buffer.getInt()];
        byte key = (byte) 171;
        for (int i = 0; i < text.length; i++) {
            byte encoded = buffer.get();
            text[i] = (byte) (encoded ^ key);
            key = encoded;
        }
        assertThat(buffer.hasRemaining()).isFalse();
        return new String(text, UTF_8);
    }
}
