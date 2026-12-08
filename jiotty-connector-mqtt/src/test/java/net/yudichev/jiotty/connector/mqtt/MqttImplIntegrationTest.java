package net.yudichev.jiotty.connector.mqtt;

import net.yudichev.jiotty.common.async.ExecutorFactoryImpl;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.throttling.ThresholdThrottlingConsumerFactory;
import org.eclipse.paho.client.mqttv3.IMqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttAsyncClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.yudichev.jiotty.common.lang.CompletableFutures.toFutureOfList;
import static org.assertj.core.api.Assertions.assertThat;

/// Integration tests for [MqttImpl] against a real in-JVM MQTT broker ([EmbeddedMqttBrokerExtension]). Unlike a mock-based test, these exercise genuine broker
/// semantics — retained-message redelivery on subscribe, per-subscription delivery, reconnect resubscription — which is where the subtle subscription-sharing
/// behaviour actually lives.
class MqttImplIntegrationTest {
    @RegisterExtension
    static final EmbeddedMqttBrokerExtension broker = new EmbeddedMqttBrokerExtension();
    private static final Duration AWAIT_TIMEOUT = Duration.ofSeconds(10);
    private static final long PAHO_OP_TIMEOUT_MILLIS = 10_000;
    private static final String BEFORE_RECONNECT = "before-reconnect";
    private static final String AFTER_RECONNECT = "after-reconnect";
    private static final ExecutorFactoryImpl executorFactory = new ExecutorFactoryImpl();

    private final List<MqttImpl> startedClients = new ArrayList<>();
    private final List<Closeable> subscriptions = new ArrayList<>();
    /// Publishes this test's retained messages, connected on the first publish and shared by the rest, because each Paho connect takes about 300 ms. `null`
    /// before the test's first publish and once the publisher is closed.
    private @Nullable IMqttAsyncClient publisher;

    @AfterEach
    void tearDown() throws MqttException {
        subscriptions.forEach(Closeable::close);
        startedClients.forEach(MqttImpl::stop);
        closePublisher();
    }

    /// Every local subscriber to a filter — not just the first — must receive the broker's retained message for that filter. In production a single
    /// car-server process shares one [MqttImpl] connection across all users, and each user's car-control subscribes to the same retained telemetry-CA topic;
    /// the second and later subscribers must see the CA too, otherwise their vehicle telemetry never starts.
    @Test
    void retainedMessageReachesEverySubscriberToTheSameFilterNotJustTheFirst() throws Exception {
        // The infra publisher (mosquitto_pub -r) leaves a retained message on the topic before any app subscribes.
        String topic = uniqueTopic();
        publishRetained(topic, "CA-PAYLOAD");

        MqttImpl client = newConnectedClient();

        CompletableFuture<String> firstSubscriber = subscribeAwaitingPayload(client, topic);
        assertThat(firstSubscriber).succeedsWithin(AWAIT_TIMEOUT).isEqualTo("CA-PAYLOAD");

        CompletableFuture<String> secondSubscriber = subscribeAwaitingPayload(client, topic);
        assertThat(secondSubscriber).succeedsWithin(AWAIT_TIMEOUT).isEqualTo("CA-PAYLOAD");
    }

    /// Two subscribers to the same filter both receive its messages; closing one subscription stops only that one and leaves the other receiving.
    @Test
    void unsubscribingOneSubscriberStopsOnlyThatSubscription() throws Exception {
        String topic = uniqueTopic();
        MqttImpl client = newConnectedClient();

        var subscriberAPayloads = new CopyOnWriteArrayList<String>();
        Closeable subscriberA = client.subscribe(topic, (_, payload) -> subscriberAPayloads.add(payload));
        subscriptions.add(subscriberA);

        var subscriberBPayloads = new CopyOnWriteArrayList<String>();
        var subscriberBFirst = new CompletableFuture<String>();
        var subscriberBSecond = new CompletableFuture<String>();
        subscriptions.add(client.subscribe(topic, (_, payload) -> {
            subscriberBPayloads.add(payload);
            (subscriberBPayloads.size() == 1 ? subscriberBFirst : subscriberBSecond).complete(payload);
        }));

        // both subscribers receive the first retained value
        publishRetained(topic, "v1");
        assertThat(subscriberBFirst).succeedsWithin(AWAIT_TIMEOUT).isEqualTo("v1");

        // subscriber A leaves; subscriber B stays subscribed
        subscriberA.close();

        // a second retained value reaches only the still-subscribed B
        publishRetained(topic, "v2");
        assertThat(subscriberBSecond).succeedsWithin(AWAIT_TIMEOUT).isEqualTo("v2");
        assertThat(subscriberAPayloads).containsExactly("v1");
    }

    /// A subscriber arriving after the clear gets the next live message first, where an uncleared topic would hand it the retained value ahead of it. The
    /// sibling topic's retained marker is what shows the subscription is in place before the live message goes out.
    @Test
    void clearedRetainedMessageIsNotDeliveredToALaterSubscriber() throws Exception {
        String prefix = uniqueTopic();
        String topic = prefix + "/value";
        publishRetained(topic, "stale");
        publishRetained(prefix + "/marker", "subscribed");
        MqttImpl client = newConnectedClient();

        assertThat(client.clearRetained(topic)).succeedsWithin(AWAIT_TIMEOUT);

        var subscriptionConfirmation = new CompletableFuture<Void>();
        var firstValue = new CompletableFuture<String>();
        subscriptions.add(newConnectedClient().subscribe(prefix + "/#", (receivedTopic, payload) -> {
            if (receivedTopic.equals(topic)) {
                firstValue.complete(payload);
            } else {
                subscriptionConfirmation.complete(null);
            }
        }));
        assertThat(subscriptionConfirmation).succeedsWithin(AWAIT_TIMEOUT);
        publishRetained(topic, "live");
        assertThat(firstValue).succeedsWithin(AWAIT_TIMEOUT).isEqualTo("live");
    }

    /// Clearing more topics at once than the client may have awaiting the broker's acknowledgement still clears every one of them.
    @Test
    void clearingMoreTopicsAtOnceThanTheInFlightWindowClearsThemAll() throws Exception {
        String prefix = uniqueTopic();
        List<String> topics = IntStream.range(0, MqttConnectOptions.MAX_INFLIGHT_DEFAULT * 2).mapToObj(i -> prefix + "/" + i).toList();
        for (String topic : topics) {
            publishRetained(topic, "stale");
        }
        MqttImpl client = newConnectedClient();

        CompletableFuture<List<Void>> clears = topics.stream().map(client::clearRetained).collect(toFutureOfList());

        assertThat(clears).succeedsWithin(AWAIT_TIMEOUT);
    }

    /// After the broker drops the connection and the session and the client auto-reconnects, [MqttImpl] restores its subscriptions, so a message published
    /// after the reconnect is still delivered.
    @Test
    void restoresSubscriptionAfterBrokerReconnect() throws Exception {
        String topic = uniqueTopic();
        publishRetained(topic, BEFORE_RECONNECT);
        MqttImpl client = newConnectedClient();

        var reconnected = new CompletableFuture<Void>();
        subscriptions.add(client.subscribeToConnectionStatus(status -> {
            if (status instanceof Mqtt.Connected(boolean reconnect) && reconnect) {
                reconnected.complete(null);
            }
        }));
        PayloadReceipts receipts = subscribeRecordingReceipts(client, topic);

        disconnectAllClientsOnceSubscribed(receipts);
        assertThat(reconnected).succeedsWithin(AWAIT_TIMEOUT);

        publishRetained(topic, AFTER_RECONNECT);
        assertThat(receipts.afterReconnect()).succeedsWithin(AWAIT_TIMEOUT);
    }

    /// Two subscribers to the same filter must BOTH keep receiving after a reconnect: the restore path registers one fan-out listener per filter, so neither
    /// subscriber is dropped when the broker drops the connection.
    @Test
    void afterReconnectEverySubscriberToTheSameFilterStillReceives() throws Exception {
        String topic = uniqueTopic();
        publishRetained(topic, BEFORE_RECONNECT);
        MqttImpl client = newConnectedClient();

        var reconnected = new CompletableFuture<Void>();
        subscriptions.add(client.subscribeToConnectionStatus(status -> {
            if (status instanceof Mqtt.Connected(boolean reconnect) && reconnect) {
                reconnected.complete(null);
            }
        }));
        PayloadReceipts receiptsA = subscribeRecordingReceipts(client, topic);
        PayloadReceipts receiptsB = subscribeRecordingReceipts(client, topic);

        disconnectAllClientsOnceSubscribed(receiptsA, receiptsB);
        assertThat(reconnected).succeedsWithin(AWAIT_TIMEOUT);

        publishRetained(topic, AFTER_RECONNECT);
        assertThat(receiptsA.afterReconnect()).succeedsWithin(AWAIT_TIMEOUT);
        assertThat(receiptsB.afterReconnect()).succeedsWithin(AWAIT_TIMEOUT);
    }

    @Test
    void restoresSubscriptionsAfterReconnectEvenWhenAConnectionStatusListenerThrows() throws Exception {
        String topic = uniqueTopic();
        publishRetained(topic, BEFORE_RECONNECT);
        MqttImpl client = newConnectedClient();

        var reconnected = new CompletableFuture<Void>();
        subscriptions.add(client.subscribeToConnectionStatus(status -> {
            if (status instanceof Mqtt.Connected(boolean reconnect) && reconnect) {
                reconnected.complete(null);
                throw new IllegalStateException("listener failed");
            }
        }));
        PayloadReceipts receipts = subscribeRecordingReceipts(client, topic);

        disconnectAllClientsOnceSubscribed(receipts);
        assertThat(reconnected).succeedsWithin(AWAIT_TIMEOUT);

        publishRetained(topic, AFTER_RECONNECT);
        assertThat(receipts.afterReconnect()).succeedsWithin(AWAIT_TIMEOUT);
    }

    @Test
    void reportsALostConnectionEvenWhenAConnectionStatusListenerThrows() throws Exception {
        var reportedLoss = new CompletableFuture<Throwable>();
        MqttImpl client = newConnectedClient((_, _, _) -> reportedLoss::complete);
        subscriptions.add(client.subscribeToConnectionStatus(status -> {
            if (status instanceof Mqtt.Disconnected) {
                throw new IllegalStateException("listener failed");
            }
        }));

        disconnectAllClients();

        assertThat(reportedLoss).succeedsWithin(AWAIT_TIMEOUT);
    }

    private MqttImpl newConnectedClient() throws Exception {
        return newConnectedClient((_, _, _) -> _ -> {});
    }

    private MqttImpl newConnectedClient(ThresholdThrottlingConsumerFactory<Throwable> throttledLoggerFactory) throws Exception {
        IMqttAsyncClient pahoClient = new MqttAsyncClient(broker.serverUri(), "client-" + UUID.randomUUID(), new MemoryPersistence());
        MqttImpl client = new MqttImpl(pahoClient, executorFactory, throttledLoggerFactory, _ -> {}, new ListenerBackedTaskExceptionHandlerRegistry(),
                                       System::nanoTime, 0.0);
        client.start();
        startedClients.add(client);
        var connected = new CompletableFuture<Void>();
        subscriptions.add(client.subscribeToConnectionStatus(status -> {
            if (status instanceof Mqtt.Connected) {
                connected.complete(null);
            }
        }));
        assertThat(connected).succeedsWithin(AWAIT_TIMEOUT);
        return client;
    }

    private CompletableFuture<String> subscribeAwaitingPayload(MqttImpl client, String topicFilter) {
        var received = new CompletableFuture<String>();
        subscriptions.add(client.subscribe(topicFilter, (_, payload) -> received.complete(payload)));
        return received;
    }

    private PayloadReceipts subscribeRecordingReceipts(MqttImpl client, String topicFilter) {
        var receipts = new PayloadReceipts(new CompletableFuture<>(), new CompletableFuture<>());
        subscriptions.add(client.subscribe(topicFilter, (_, payload) -> {
            if (payload.equals(BEFORE_RECONNECT)) {
                receipts.beforeReconnect().complete(null);
            } else if (payload.equals(AFTER_RECONNECT)) {
                receipts.afterReconnect().complete(null);
            }
        }));
        return receipts;
    }

    /// Drops every client once each subscription has received [#BEFORE_RECONNECT]. The broker sends that payload only after it has processed the
    /// subscription.
    private void disconnectAllClientsOnceSubscribed(PayloadReceipts... receiptsOfEachSubscription) throws MqttException {
        for (PayloadReceipts receipts : receiptsOfEachSubscription) {
            assertThat(receipts.beforeReconnect()).succeedsWithin(AWAIT_TIMEOUT);
        }
        disconnectAllClients();
    }

    private void publishRetained(String topic, String payload) throws MqttException {
        var message = new MqttMessage(payload.getBytes(UTF_8));
        message.setQos(1);
        message.setRetained(true);
        connectedPublisher().publish(topic, message).waitForCompletion(PAHO_OP_TIMEOUT_MILLIS);
    }

    private IMqttAsyncClient connectedPublisher() throws MqttException {
        if (publisher == null) {
            IMqttAsyncClient client = new MqttAsyncClient(broker.serverUri(), "retain-pub-" + UUID.randomUUID(), new MemoryPersistence());
            client.connect().waitForCompletion(PAHO_OP_TIMEOUT_MILLIS);
            publisher = client;
        }
        return publisher;
    }

    /// Closes this test's retained-message publisher before the broker drops every client, so the next publish connects a new one.
    private void disconnectAllClients() throws MqttException {
        closePublisher();
        broker.disconnectAllClients();
    }

    @SuppressWarnings("AssignmentToNull") // null makes the next publish connect a new publisher
    private void closePublisher() throws MqttException {
        if (publisher != null) {
            if (publisher.isConnected()) {
                // Paho completes the disconnect once it has sent DISCONNECT, which the broker may not have processed yet.
                CompletableFuture<Void> disconnectProcessed = broker.disconnectProcessed(publisher.getClientId());
                publisher.disconnect().waitForCompletion(PAHO_OP_TIMEOUT_MILLIS);
                assertThat(disconnectProcessed).succeedsWithin(AWAIT_TIMEOUT);
            }
            publisher.close();
            publisher = null;
        }
    }

    private static String uniqueTopic() {
        return "it/" + UUID.randomUUID();
    }

    /// The receipts of one subscription: [#beforeReconnect] completes when the subscription first receives [#BEFORE_RECONNECT], and [#afterReconnect] when
    /// it first receives [#AFTER_RECONNECT].
    private record PayloadReceipts(CompletableFuture<Void> beforeReconnect, CompletableFuture<Void> afterReconnect) {
        PayloadReceipts {
            checkNotNull(beforeReconnect);
            checkNotNull(afterReconnect);
        }
    }
}
