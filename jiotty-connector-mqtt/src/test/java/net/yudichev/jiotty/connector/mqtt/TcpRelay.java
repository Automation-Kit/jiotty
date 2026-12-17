package net.yudichev.jiotty.connector.mqtt;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;

/// A TCP relay that accepts connections on an ephemeral port of an address and forwards each of them to a target port on the same address.
final class TcpRelay implements AutoCloseable {
    private static final Logger logger = LogManager.getLogger(TcpRelay.class);

    private final ServerSocket serverSocket;
    private final int targetPort;
    /// Both sockets of every relayed connection that is open.
    private final Set<Socket> openSockets = ConcurrentHashMap.newKeySet();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    TcpRelay(InetAddress address, int targetPort) {
        checkNotNull(address);
        checkArgument(targetPort > 0 && targetPort <= 65_535, "targetPort out of range: %s", targetPort);
        this.targetPort = targetPort;
        serverSocket = getAsUnchecked(() -> new ServerSocket(0, 0, address));
        executor.execute(this::acceptConnections);
    }

    @Override
    public void close() {
        closeSafelyIfNotNull(logger, serverSocket);
        dropConnections();
        // ends the pumps of a connection that the relay accepted while dropConnections() ran
        executor.shutdownNow();
    }

    /// Closes both sockets of every relayed connection. Each end of a relayed connection sees the closing as the network dropping the connection. The relay
    /// goes on accepting connections.
    void dropConnections() {
        closeSafelyIfNotNull(logger, openSockets);
    }

    private void acceptConnections() {
        while (!serverSocket.isClosed()) {
            try {
                relay(serverSocket.accept());
            } catch (IOException e) {
                logger.debug("Relay on port {} failed to accept a connection", port(), e);
            }
        }
    }

    private void relay(Socket source) {
        Socket target;
        try {
            target = new Socket(serverSocket.getInetAddress(), targetPort);
        } catch (IOException e) {
            logger.debug("Relay on port {} failed to connect to port {}", port(), targetPort, e);
            closeSafelyIfNotNull(logger, source);
            return;
        }
        openSockets.add(source);
        openSockets.add(target);
        try {
            executor.execute(() -> pump(source, target));
            executor.execute(() -> pump(target, source));
        } catch (RejectedExecutionException e) {
            logger.debug("Relay on port {} closed while relaying a connection", port(), e);
            closeConnection(source, target);
        }
    }

    int port() {
        return serverSocket.getLocalPort();
    }

    /// Copies the bytes that `from` receives to `to` until either socket closes, then closes both.
    private void pump(Socket from, Socket to) {
        try {
            from.getInputStream().transferTo(to.getOutputStream());
        } catch (IOException e) {
            logger.debug("Relayed connection {} -> {} failed", from, to, e);
        }
        closeConnection(from, to);
    }

    private void closeConnection(Socket one, Socket other) {
        openSockets.remove(one);
        openSockets.remove(other);
        closeSafelyIfNotNull(logger, one, other);
    }
}
