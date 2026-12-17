package net.yudichev.jiotty.connector.mqtt;

import io.moquette.broker.Server;
import io.moquette.broker.config.IConfig;
import io.moquette.broker.config.MemoryConfig;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.net.InetAddress;
import java.util.Properties;

import static com.google.common.base.Preconditions.checkState;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.net.LoopbackPorts.findFreeLoopbackPort;

/// A JUnit 5 extension that boots a real in-JVM Moquette MQTT broker for MQTT integration tests. The extension mirrors EmbeddedPostgresExtension in the
/// persistence modules. The broker starts once per test class and is reachable over loopback on an ephemeral port, with no Docker dependency.
///
/// Use the extension to exercise [MqttImpl] against genuine MQTT semantics that mock- or in-memory-based tests cannot reproduce:
/// - retained-message redelivery;
/// - per-subscription delivery;
/// - resubscription after a reconnect.
///
/// The broker keeps retained state for its whole lifetime, so each test must use its own unique topics to stay isolated.
public final class EmbeddedMqttBrokerExtension implements BeforeAllCallback, AfterAllCallback {
    /// The loopback address that the broker and [TcpRelay] bind, and that [#serverUri] returns. A single literal keeps all three on the same address.
    private static final String HOST = "127.0.0.1";

    /// The running broker; `null` before it is started and after it is stopped.
    private @Nullable Server broker;
    /// The relay between the clients and the broker; `null` before the broker is started and after it is stopped.
    private @Nullable TcpRelay clientRelay;

    @Override
    public void beforeAll(ExtensionContext context) {
        var properties = new Properties();
        int brokerPort = findFreeLoopbackPort();
        properties.setProperty(IConfig.HOST_PROPERTY_NAME, HOST);
        properties.setProperty(IConfig.PORT_PROPERTY_NAME, Integer.toString(brokerPort));
        properties.setProperty(IConfig.PERSISTENCE_ENABLED_PROPERTY_NAME, "false");
        var server = new Server();
        asUnchecked(() -> server.startServer(new MemoryConfig(properties)));
        broker = server;
        clientRelay = new TcpRelay(getAsUnchecked(() -> InetAddress.getByName(HOST)), brokerPort);
    }

    @Override
    // null after teardown so serverUri() fails fast if it is used post-shutdown
    @SuppressWarnings("AssignmentToNull")
    public void afterAll(ExtensionContext context) {
        closeIfNotNull(clientRelay);
        clientRelay = null;
        if (broker != null) {
            broker.stopServer();
            broker = null;
        }
    }

    /// Drops the connection of every client, as a network failure does. The broker's retained messages are left in place. A Paho client that reconnects
    /// with Paho's default connect options has no subscriptions until the client subscribes again. Those options request a clean session.
    ///
    /// @implNote a TCP relay between the clients and the broker closes the connections. Moquette handles each drop on the event loop of the client's
    /// session, after every request that the client sent before the drop. [Server#disconnectAndPurgeClientState] purges the session on the calling thread.
    /// That purge fails any request that the event loop is processing for the session at the time, and the failure stops the event loop. Moquette then
    /// sends no CONNACK to any client whose session it routes to that event loop. Restarting the broker also drops every connection, and takes over 2 s,
    /// because [Server#stopServer()] waits out the quiet period of Netty's graceful shutdown.
    public void disconnectAllClients() {
        startedRelay().dropConnections();
    }

    public String serverUri() {
        return "tcp://" + HOST + ':' + startedRelay().port();
    }

    private TcpRelay startedRelay() {
        checkState(clientRelay != null, "Embedded MQTT broker is not started");
        return clientRelay;
    }
}
