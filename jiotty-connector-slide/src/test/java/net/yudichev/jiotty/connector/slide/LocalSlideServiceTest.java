package net.yudichev.jiotty.connector.slide;

import com.burgstaller.okhttp.AuthenticationCacheInterceptor;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static com.google.common.net.HttpHeaders.WWW_AUTHENTICATE;
import static com.google.common.util.concurrent.MoreExecutors.directExecutor;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.bodyOf;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static net.yudichev.jiotty.connector.slide.LocalSlideService.GET_INFO_PATH;
import static net.yudichev.jiotty.connector.slide.LocalSlideService.SET_POS_PATH;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class LocalSlideServiceTest {
    private static final String DEVICE_HOST = "192.0.2.1";

    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient client;
    @Captor
    private ArgumentCaptor<Consumer<? super OkHttpClient.Builder>> customiserCaptor;
    private @Nullable LocalSlideService service;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(eq(LocalSlideService.HTTP_SERVICE), customiserCaptor.capture())).thenReturn(client);
        service = new LocalSlideService(DEVICE_HOST, "device-code", httpClientFactory);
        service.start();
    }

    @AfterEach
    void tearDown() {
        if (service != null) {
            service.stop();
        }
    }

    @Test
    void client_answersADigestChallengeWithTheCredentialsOfTheDevice() {
        var builder = new OkHttpClient.Builder();
        customiserCaptor.getValue().accept(builder);
        OkHttpClient customisedClient = builder.build();
        Response challenge = response(new Request.Builder().url("http://" + DEVICE_HOST + GET_INFO_PATH).build(), UNAUTHORIZED_401, "{}")
                .newBuilder()
                .header(WWW_AUTHENTICATE, "Digest realm=\"slide\", nonce=\"nonce-1\", qop=\"auth\", algorithm=MD5")
                .build();

        Request repeatedRequest = getAsUnchecked(() -> customisedClient.authenticator().authenticate(null, challenge));

        assertThat(repeatedRequest).isNotNull();
        assertThat(repeatedRequest.header(AUTHORIZATION)).startsWith("Digest ").contains("username=\"user\"", "nonce=\"nonce-1\"");
        assertThat(customisedClient.interceptors()).singleElement().isInstanceOf(AuthenticationCacheInterceptor.class);
    }

    @Test
    void getSlideInfo_readsThePositionFromTheConfiguredHost() {
        List<Request> requests = stubCalls(client, request -> response(request, OK_200, Json.stringify(SlideInfo.of(0.5))));

        CompletableFuture<SlideInfo> slideInfo = service.getSlideInfo(1, directExecutor());

        assertThat(slideInfo).succeedsWithin(Duration.ZERO).isEqualTo(SlideInfo.of(0.5));
        assertThat(requests).singleElement().extracting(request -> request.url().toString()).isEqualTo("http://" + DEVICE_HOST + GET_INFO_PATH);
    }

    @Test
    void setSlidePosition_sendsThePositionToTheConfiguredHostAndCompletesOnTheGivenExecutor() {
        List<Request> requests = stubCalls(client, request -> response(request, OK_200, setPositionResponse("success")));
        var submittedTasks = new ArrayList<Runnable>();

        CompletableFuture<Void> result = service.setSlidePosition(1, 0.25, submittedTasks::add);

        assertThat(result).isNotDone();
        assertThat(submittedTasks).singleElement().satisfies(Runnable::run);
        assertThat(result).succeedsWithin(Duration.ZERO);
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.url()).hasToString("http://" + DEVICE_HOST + SET_POS_PATH);
            assertThat(bodyOf(request)).isEqualTo("{\"pos\":0.25}");
        });
    }

    @Test
    void setSlidePosition_theDeviceRespondsWithAFailure_fails() {
        stubCalls(client, request -> response(request, OK_200, setPositionResponse("motor blocked")));

        CompletableFuture<Void> result = service.setSlidePosition(1, 0.25, directExecutor());

        assertThat(result).failsWithin(Duration.ZERO)
                          .withThrowableThat()
                          .withMessageEndingWith("Failed to set slide position: motor blocked");
    }

    @Test
    void callsAfterStop_returnFuturesThatNeverComplete() {
        LocalSlideService service = this.service;
        service.stop();
        this.service = null;

        assertThat(service.getSlideInfo(1, directExecutor())).isNotDone();
        assertThat(service.setSlidePosition(1, 0.25, directExecutor())).isNotDone();
    }

    private static String setPositionResponse(String response) {
        return Json.stringify(LocalSlideResponse.builder().setResponse(response).build());
    }
}
