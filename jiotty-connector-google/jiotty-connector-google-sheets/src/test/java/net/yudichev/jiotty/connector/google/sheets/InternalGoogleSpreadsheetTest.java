package net.yudichev.jiotty.connector.google.sheets;

import com.google.api.client.auth.oauth2.BearerToken;
import com.google.api.client.auth.oauth2.Credential;
import com.google.api.services.sheets.v4.Sheets;
import com.google.api.services.sheets.v4.model.Sheet;
import com.google.api.services.sheets.v4.model.SheetProperties;
import com.google.api.services.sheets.v4.model.Spreadsheet;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.OkHttpStubs.PendingCall;
import net.yudichev.jiotty.connector.google.common.GoogleAuthorization;
import okhttp3.OkHttpClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static java.nio.charset.StandardCharsets.UTF_8;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.TOO_MANY_REQUESTS_429;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.createResponseWithUnreadableBody;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubDeferredCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.takeOnlyPendingCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class InternalGoogleSpreadsheetTest {
    @Mock
    private Sheets sheets;
    @Mock
    private GoogleAuthorization authorization;
    @Mock
    private OkHttpClient httpClient;
    private CompletableFuture<byte[]> export;
    private PendingCall pendingCall;

    @BeforeEach
    void setUp() {
        when(authorization.getCredential()).thenReturn(new Credential(BearerToken.authorizationHeaderAccessMethod()).setAccessToken("token"));
        List<PendingCall> pendingCalls = stubDeferredCalls(httpClient);
        var sheet = new Sheet().setProperties(new SheetProperties().setTitle("Invoice").setSheetId(7));
        var spreadsheet = new InternalGoogleSpreadsheet(sheets,
                                                        new Spreadsheet().setSpreadsheetId("spreadsheet-id").setSheets(List.of(sheet)),
                                                        () -> authorization,
                                                        httpClient);
        export = spreadsheet.export("Invoice");
        pendingCall = takeOnlyPendingCall(pendingCalls);
    }

    @Test
    void export_completesWithTheContentOfTheNamedSheet() {
        assertThat(pendingCall.request().url().encodedPath()).isEqualTo("/spreadsheets/d/spreadsheet-id/export");
        assertThat(pendingCall.request().url().queryParameter("gid")).isEqualTo("7");
        assertThat(pendingCall.request().header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + "token");

        pendingCall.respond(OK_200, "pdf content");

        assertThat(export).succeedsWithin(Duration.ZERO).isEqualTo("pdf content".getBytes(UTF_8));
    }

    @Test
    void export_errorResponse_failsWithTheStatusAndBody() {
        pendingCall.respond(TOO_MANY_REQUESTS_429, "slow down");

        assertThat(export).failsWithin(Duration.ZERO)
                          .withThrowableThat()
                          .havingCause()
                          .isInstanceOfSatisfying(HttpResponseException.class, e -> {
                              assertThat(e.statusCode()).isEqualTo(TOO_MANY_REQUESTS_429);
                              assertThat(e.body()).isEqualTo("slow down");
                          });
    }

    @Test
    void export_unreadableBody_fails() {
        var failure = new IOException("connection reset");

        pendingCall.respond(createResponseWithUnreadableBody(pendingCall.request(), OK_200, failure));

        assertThat(export).failsWithin(Duration.ZERO).withThrowableThat().havingRootCause().isSameAs(failure);
    }

    @Test
    void export_transportFailure_fails() {
        pendingCall.fail(new IOException("network down"));

        assertThat(export).failsWithin(Duration.ZERO).withThrowableThat().withCauseInstanceOf(IOException.class).withMessageContaining("network down");
    }
}
