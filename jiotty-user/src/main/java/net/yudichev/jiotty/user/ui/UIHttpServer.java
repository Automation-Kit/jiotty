package net.yudichev.jiotty.user.ui;

public interface UIHttpServer {
    /// The root path under which every UI HTTP endpoint is mounted — `/ui/api/*` for the per-user API surface, `/ui/*` for static SPA resources. Used by every
    /// [ServletMount] in this package and by external callers (e.g. email/HTML templates) that need to construct UI links.
    String PATH_ROOT = "/ui";

    /// Request-attribute key that overrides the default `path` tag, which the server's request timing otherwise derives from the URL. The value becomes a
    /// metric tag, so a value, if present, must be a [String] from a small fixed set and never anything request-specific. A matched handler's full URL path
    /// and a [ServletMount]'s context path are such values.
    String ROUTE_NAME_ATTRIBUTE = "metrics.routeName";

    int listenPort();
}
