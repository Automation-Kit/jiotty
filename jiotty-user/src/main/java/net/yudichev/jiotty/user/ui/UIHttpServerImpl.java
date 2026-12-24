package net.yudichev.jiotty.user.ui;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableSet;
import com.google.inject.BindingAnnotation;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Closeable;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.server.Handler;
import org.eclipse.jetty.server.HttpConfiguration;
import org.eclipse.jetty.server.HttpConnectionFactory;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.server.handler.ContextHandler;
import org.eclipse.jetty.server.handler.ContextHandlerCollection;
import org.eclipse.jetty.server.handler.EventsHandler;
import org.eclipse.jetty.util.NanoTime;
import org.eclipse.jetty.util.thread.QueuedThreadPool;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.time.Duration;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;

/// Thin Jetty host. Composes all injected [ServletMount]s into a single [ContextHandlerCollection], which routes by the longest matching context path. Installs
/// [JsonErrorHandler] as the server-wide error handler. A request that matches no mount then gets a JSON `{"error":"Not found"}` envelope through
/// [Response#writeError].
///
/// The handler chain is wrapped in an [EventsHandler] subclass that publishes two request-level timers to Micrometer, tagged by `method`, `status`, and
/// `path`:
///   - `http_response_begin_seconds` — recorded when Jetty fires the `onResponseBegin` callback, i.e. at the moment the response is committed (TTFB).
///     Meaningful for streaming endpoints (SSE) as well as buffered ones — it captures the time the server spends between accepting the request and writing
///     the first response byte.
///   - `http_request_seconds` — recorded when Jetty fires `onComplete` at full request completion. For non-streaming endpoints it mirrors
///     `http_response_begin_seconds`; for SSE it measures session length, which is informational rather than a TTFB signal.
///
/// The `path` tag is derived from the request attribute named [UIHttpServer#ROUTE_NAME_ATTRIBUTE] when present (set by [UIServerRuntime#dispatchApiPath]
/// to the matched handler's full URL path). When the attribute is absent, the tag falls back to the first URL path segment of the request **if** that
/// segment is one of the [ServletMount] context paths registered with the server; any other path (browser auto-requests like `/favicon.ico`, probes, typos)
/// collapses into a single `"unmatched"` bucket, and the root `/` stays as `/`. Tag values are drawn from this bounded identifier set only.
final class UIHttpServerImpl extends BaseLifecycleComponent implements UIHttpServer {
    /// Bounded request-handling thread pool. Async responses, SSE streams included, are written without blocking, so a stream holds a thread of this pool
    /// only while a write is being started; the max is sized for concurrent short requests across the user base, not for stream count.
    @VisibleForTesting
    static final int MAX_THREADS = 32;
    @VisibleForTesting
    static final int MIN_THREADS = 8;
    /// The prefix of the name of each request-handling thread.
    @VisibleForTesting
    static final String THREAD_POOL_NAME = "ui-http";
    /// How long a connection may make no progress before Jetty closes it, reclaiming both an idle keep-alive connection and a peer that stops reading
    /// mid-response. A request suspended in async is exempt, held open by the servlet layer's own idle-timeout listener, so an SSE stream's lifetime is
    /// its token's expiry.
    @VisibleForTesting
    static final Duration IDLE_TIMEOUT = Duration.ofSeconds(30);
    /// Time to first byte, recorded when Jetty commits the response.
    @VisibleForTesting
    static final String TTFB_TIMER = "http_response_begin_seconds";
    @VisibleForTesting
    static final String TOTAL_TIMER = "http_request_seconds";
    /// The `path` tag every request outside the registered top-level segments is counted under.
    @VisibleForTesting
    static final String UNMATCHED_PATH = "unmatched";
    /// The `method` tag of a request whose HTTP method is not one of [#TAGGED_METHODS].
    @VisibleForTesting
    static final String OTHER_METHOD = "other";
    /// The HTTP methods that have a `method` tag of their own. An unauthenticated client can send any text as the method, and each new tag value adds timers
    /// that are never removed.
    private static final ImmutableSet<String> TAGGED_METHODS = ImmutableSet.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
    private static final Logger logger = LogManager.getLogger(UIHttpServerImpl.class);
    /// Accept backlog bound: excess inbound connections are refused by the OS rather than queued unbounded.
    private static final int ACCEPT_QUEUE_SIZE = 128;
    /// Request header size cap — app-side defence-in-depth alongside the Caddy edge header cap.
    private static final int REQUEST_HEADER_SIZE_BYTES = 16 * 1024;
    /// Listen port asking the OS to pick a free one, which [#listenPort] then reports.
    private static final int EPHEMERAL_PORT = 0;

    private final Set<ServletMount> servletMounts;
    private final MeterRegistry meterRegistry;
    private final QueuedThreadPool threadPool;
    private final Server server;
    private final ServerConnector connector;

    @Inject
    public UIHttpServerImpl(@ListenPort int listenPort, Set<ServletMount> servletMounts, MeterRegistry meterRegistry) {
        this(listenPort, servletMounts, meterRegistry, IDLE_TIMEOUT);
    }

    /// Takes the idle timeout so a test can pin the reclaim behaviour without waiting out the production [#IDLE_TIMEOUT].
    @VisibleForTesting
    UIHttpServerImpl(int listenPort, Set<ServletMount> servletMounts, MeterRegistry meterRegistry, Duration idleTimeout) {
        this(listenPort, servletMounts, meterRegistry, idleTimeout, Optional.empty());
    }

    /// @param bindHost the address to bind, empty in production so every interface is served. A test passes the one address its client dials, so the port it
    ///                 is handed is one it holds there rather than one another process can still claim.
    @VisibleForTesting
    UIHttpServerImpl(int listenPort, Set<ServletMount> servletMounts, MeterRegistry meterRegistry, Duration idleTimeout, Optional<String> bindHost) {
        this.servletMounts = checkNotNull(servletMounts, "servletMounts");
        this.meterRegistry = checkNotNull(meterRegistry, "meterRegistry");
        checkNotNull(idleTimeout, "idleTimeout");
        checkArgument(listenPort >= 0 && listenPort <= 65_535, "listenPort: %s", listenPort);
        // An internal invariant, not an argument check: the only production caller passes IDLE_TIMEOUT, and no binding or config reaches this.
        assert idleTimeout.isPositive() : "idleTimeout must be positive: " + idleTimeout;
        threadPool = new QueuedThreadPool(MAX_THREADS, MIN_THREADS);
        threadPool.setName(THREAD_POOL_NAME);
        server = new Server(threadPool);
        var httpConfig = new HttpConfiguration();
        httpConfig.setFormEncodedMethods("POST");
        httpConfig.setRequestHeaderSize(REQUEST_HEADER_SIZE_BYTES);
        connector = new ServerConnector(server, new HttpConnectionFactory(httpConfig));
        connector.setPort(listenPort);
        connector.setAcceptQueueSize(ACCEPT_QUEUE_SIZE);
        connector.setIdleTimeout(idleTimeout.toMillis());
        if (listenPort == EPHEMERAL_PORT) {
            // SO_REUSEADDR earns its keep on a configured port, where it allows a restart to re-bind while old connections linger in TIME_WAIT. An
            // ephemeral port has nothing to re-bind. On BSD the flag lets this wildcard bind coexist with a process already listening on 127.0.0.1 at
            // the same port. The kernel then routes localhost connections to that more specific listener, and callers reach that process in place of
            // this server.
            connector.setReuseAddress(false);
        }
        // Binding one address rather than the wildcard is what makes the port exclusively ours: nothing can then take the same port on that address behind us.
        bindHost.ifPresent(connector::setHost);
        server.addConnector(connector);
    }

    @Override
    public int listenPort() {
        return whenStartedAndNotLifecycling(connector::getLocalPort);
    }

    @Override
    protected void doStart() {
        registerThreadPoolMetrics();
        var contexts = new ContextHandlerCollection();
        for (ServletMount mount : servletMounts) {
            contexts.addHandler(mount.buildHandler());
        }
        server.setHandler(new TimingEventsHandler(contexts, meterRegistry, collectAllowedFirstSegments(contexts)));
        server.setErrorHandler(new JsonErrorHandler());
        asUnchecked(server::start);
    }

    /// Publishes the request-handling pool's saturation to Micrometer under the standard `jetty_threads_*`
    /// names (busy/idle vs configured max) so the shared thread ceiling is observable and alertable.
    private void registerThreadPoolMetrics() {
        Gauge.builder("jetty_threads_config_max", threadPool, QueuedThreadPool::getMaxThreads).register(meterRegistry);
        Gauge.builder("jetty_threads_config_min", threadPool, QueuedThreadPool::getMinThreads).register(meterRegistry);
        Gauge.builder("jetty_threads_current", threadPool, QueuedThreadPool::getThreads).register(meterRegistry);
        Gauge.builder("jetty_threads_idle", threadPool, QueuedThreadPool::getIdleThreads).register(meterRegistry);
        Gauge.builder("jetty_threads_busy", threadPool, p -> p.getThreads() - p.getIdleThreads()).register(meterRegistry);
        Gauge.builder("jetty_threads_jobs", threadPool, QueuedThreadPool::getQueueSize).register(meterRegistry);
    }

    /// Normalises each registered [ContextHandler]'s context path to its first URL segment (e.g. `/ui/api` → `/ui`, `/admin/api` → `/admin`, `/ui` → `/ui`).
    /// The resulting set is the bounded universe of legal `path` tag values for requests that do not carry a [UIHttpServer#ROUTE_NAME_ATTRIBUTE] override;
    /// everything outside it collapses to `"unmatched"` in [TimingEventsHandler#resolvePath].
    private static ImmutableSet<String> collectAllowedFirstSegments(ContextHandlerCollection contexts) {
        var prefixes = ImmutableSet.<String>builder();
        for (Handler child : contexts.getHandlers()) {
            if (child instanceof ContextHandler ctx) {
                String contextPath = ctx.getContextPath();
                if (contextPath != null && !contextPath.isEmpty()) {
                    int secondSlash = contextPath.indexOf('/', 1);
                    prefixes.add(secondSlash == -1 ? contextPath : contextPath.substring(0, secondSlash));
                }
            }
        }
        return prefixes.build();
    }

    @Override
    protected void doStop() {
        Closeable.closeSafelyIfNotNull(logger, server::stop);
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface ListenPort {
    }

    private static final class TimingEventsHandler extends EventsHandler {
        private final MeterRegistry meterRegistry;
        private final ImmutableSet<String> allowedFirstSegments;
        private final ConcurrentMap<TimerKey, Timer> responseBeginTimers = new ConcurrentHashMap<>();
        private final ConcurrentMap<TimerKey, Timer> requestTimers = new ConcurrentHashMap<>();

        TimingEventsHandler(Handler delegate, MeterRegistry meterRegistry, ImmutableSet<String> allowedFirstSegments) {
            super(checkNotNull(delegate, "delegate"));
            this.meterRegistry = checkNotNull(meterRegistry, "meterRegistry");
            this.allowedFirstSegments = checkNotNull(allowedFirstSegments, "allowedFirstSegments");
        }

        @Override
        protected void onResponseBegin(Request request, int status, HttpFields headers) {
            record(TTFB_TIMER, responseBeginTimers, request, status);
        }

        @Override
        protected void onComplete(Request request, int status, HttpFields headers, Throwable failure) {
            record(TOTAL_TIMER, requestTimers, request, status);
        }

        private void record(String timerName, ConcurrentMap<TimerKey, Timer> cache, Request request, int status) {
            String method = request.getMethod();
            var key = new TimerKey(TAGGED_METHODS.contains(method) ? method : OTHER_METHOD, status, resolvePath(request));
            Timer timer = cache.computeIfAbsent(key, k -> Timer.builder(timerName)
                                                               .tag("method", k.method())
                                                               .tag("status", Integer.toString(k.status()))
                                                               .tag("path", k.path())
                                                               .publishPercentileHistogram()
                                                               .register(meterRegistry));
            timer.record(NanoTime.since(request.getBeginNanoTime()), NANOSECONDS);
        }

        /// Derives a bounded `path` tag. Preference order:
        ///   1. the [UIHttpServer#ROUTE_NAME_ATTRIBUTE] attribute, set by the dispatching app code (e.g. [UIServerImpl] for [ApiPathHandler] routes);
        ///   2. the first URL path segment of the request when that segment is one of the registered top-level segments (the first segment of each
        ///      [ServletMount] context path — e.g. a mount at `/ui/api` contributes `/ui`). [EventsHandler#onResponseBegin] fires before the wrapped chain
        ///      attaches the matched servlet context to the [Request], so the URL segment is the identifier available at this point.
        ///   3. `"unmatched"` for any other request path (browser auto-requests like `/favicon.ico`, probes, typos) so per-file paths cannot blow up the
        ///      `path` tag's cardinality.
        ///   4. `/` for the root path or anything that does not parse to a segment.
        private String resolvePath(Request request) {
            if (request.getAttribute(ROUTE_NAME_ATTRIBUTE) instanceof String override && !override.isEmpty()) {
                return override;
            }
            String urlPath = request.getHttpURI().getPath();
            if (urlPath == null || urlPath.isEmpty() || "/".equals(urlPath)) {
                return "/";
            }
            int secondSlash = urlPath.indexOf('/', 1);
            String firstSegment = secondSlash == -1 ? urlPath : urlPath.substring(0, secondSlash);
            return allowedFirstSegments.contains(firstSegment) ? firstSegment : UNMATCHED_PATH;
        }

        private record TimerKey(String method, int status, String path) {
        }
    }
}
