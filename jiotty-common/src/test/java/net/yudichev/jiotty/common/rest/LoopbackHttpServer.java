package net.yudichev.jiotty.common.rest;

import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import okhttp3.HttpUrl;

import java.net.InetAddress;
import java.net.InetSocketAddress;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;

/// A JDK [HttpServer] on a free port of the loopback address.
public final class LoopbackHttpServer implements AutoCloseable {
    private static final int NO_BODY = -1;

    private final HttpServer server;

    private LoopbackHttpServer(HttpServer server) {
        this.server = checkNotNull(server);
    }

    /// Starts a server that responds with a 404 to every request whose path has no handler.
    public static LoopbackHttpServer start() {
        HttpServer server = getAsUnchecked(() -> HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0));
        server.start();
        return new LoopbackHttpServer(server);
    }

    /// Registers `handler` for every request whose path starts with `path`.
    ///
    /// @return this server
    public LoopbackHttpServer addHandler(String path, HttpHandler handler) {
        server.createContext(path, handler);
        return this;
    }

    /// Registers a handler that responds with `status` and no body to every request whose path starts with `path`.
    ///
    /// @return this server
    public LoopbackHttpServer addStatusHandler(String path, int status) {
        return addHandler(path, exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(status, NO_BODY);
            }
        });
    }

    /// @param path the percent-encoded path, starting with `/`
    public HttpUrl url(String path) {
        return new HttpUrl.Builder().scheme("http")
                                    .host(server.getAddress().getAddress().getHostAddress())
                                    .port(server.getAddress().getPort())
                                    .encodedPath(path)
                                    .build();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
