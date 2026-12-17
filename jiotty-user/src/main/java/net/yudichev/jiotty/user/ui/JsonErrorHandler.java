package net.yudichev.jiotty.user.ui;

import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpStatus;
import org.eclipse.jetty.http.MimeTypes;
import org.eclipse.jetty.io.Content;
import org.eclipse.jetty.server.Request;
import org.eclipse.jetty.server.Response;
import org.eclipse.jetty.util.Callback;

import java.util.Locale;

/// JSON error responder. Writes `{"error":"<reason>"}`, the envelope that [ApiServlet#writeUnknownPath] also writes. The reason is the sentence-case form of
/// the standard HTTP status phrase for the current status code. The status is already set when this handler runs:
/// - 404 for a request that matches no mount, through [Response#writeError];
/// - whatever error status a servlet set before this handler runs, such as 404 for a missing file or 416 for a bad range.
final class JsonErrorHandler implements Request.Handler {
    @Override
    public boolean handle(Request request, Response response, Callback callback) {
        int status = response.getStatus();
        if (status <= 0) {
            status = HttpStatus.NOT_FOUND_404;
            response.setStatus(status);
        }
        response.getHeaders().put(HttpHeader.CONTENT_TYPE, MimeTypes.Type.APPLICATION_JSON_UTF_8.asString());
        Content.Sink.write(response, true, "{\"error\":\"" + sentenceCaseReason(status) + "\"}", callback);
        return true;
    }

    static String sentenceCaseReason(int status) {
        assert status > 0 : "status must be positive: " + status;
        String reason = HttpStatus.getMessage(status);
        if (reason == null || reason.isEmpty()) {
            return Integer.toString(status);
        }
        return Character.toUpperCase(reason.charAt(0)) + reason.substring(1).toLowerCase(Locale.ROOT);
    }
}
