package net.yudichev.jiotty.connector.mqtt;

import io.moquette.broker.Server;
import io.moquette.broker.config.IConfig;
import io.moquette.broker.config.MemoryConfig;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

import java.util.Properties;

import static com.google.common.base.Preconditions.checkState;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.net.LoopbackPorts.findFreeLoopbackPort;

/// JUnit 5 extension that boots a real in-JVM Moquette MQTT broker for MQTT integration tests, mirroring the embedded-Postgres extension in the persistence
/// modules: a real server (here an MQTT broker, there Postgres) started once per test class, reachable over loopback on an ephemeral port, with no Docker
/// dependency. Use it to exercise [MqttImpl] against genuine MQTT semantics — retained-message redelivery, per-subscription delivery, reconnect
/// resubscription — that mock- or in-memory-based tests cannot reproduce.
///
/// The broker keeps retained state for its whole lifetime, so each test must use its own unique topics to stay isolated.
public final class EmbeddedMqttBrokerExtension implements BeforeAllCallback, AfterAllCallback {
    /// The address the broker binds and [#serverUri] hands out — one literal, so the two can never drift onto different loopback addresses.
    private static final String HOST = "127.0.0.1";

    /// The running broker; `null` before it is started and after it is stopped.
    private @Nullable Server broker;
    private int port;

    @Override
    public void beforeAll(ExtensionContext context) {
        port = findFreeLoopbackPort();
        startBroker();
    }

    @Override
    // null after teardown so serverUri() fails fast if it is used post-shutdown
    @SuppressWarnings("AssignmentToNull")
    public void afterAll(ExtensionContext context) {
        if (broker != null) {
            broker.stopServer();
            broker = null;
        }
    }

    /// Closes every client's connection and purges its session, subscriptions included, which is what a broker restart does to its clients. A client that
    /// reconnects automatically has no subscriptions until it subscribes again. The broker's retained messages are left in place.
    ///
    /// Call [#disconnectAllClients()] only once the broker has processed every request that the clients have sent. Otherwise a client may never complete
    /// its reconnect.
    ///
    /// @implNote a real restart takes over 2 s, because [Server#stopServer()] waits out the quiet period of Netty's graceful shutdown. A purge that removes
    /// a session while Moquette is still processing one of that session's subscriptions fails the subscription with a [NullPointerException]. Moquette
    /// then sends no CONNACK for the next CONNECT of any client whose session it routes to the event processor that was handling the failed subscription.
    public void disconnectAllClients() {
        Server server = broker;
        checkState(server != null, "Embedded MQTT broker is not started");
        server.listConnectedClients().forEach(client -> server.disconnectAndPurgeClientState(client.getClientID()));
    }

    public String serverUri() {
        checkState(broker != null, "Embedded MQTT broker is not started");
        return "tcp://" + HOST + ':' + port;
    }

    private void startBroker() {
        var properties = new Properties();
        properties.setProperty(IConfig.HOST_PROPERTY_NAME, HOST);
        properties.setProperty(IConfig.PORT_PROPERTY_NAME, Integer.toString(port));
        properties.setProperty(IConfig.PERSISTENCE_ENABLED_PROPERTY_NAME, "false");
        var server = new Server();
        var config = new MemoryConfig(properties);
        asUnchecked(() -> server.startServer(config));
        broker = server;
    }

}
