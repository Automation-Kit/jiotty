package net.yudichev.jiotty.connector.tesla.wallconnector;

import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TeslaWallConnectorImplTest {
    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient client;
    private @Nullable TeslaWallConnectorImpl wallConnector;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(TeslaWallConnectorImpl.HTTP_SERVICE)).thenReturn(client);
        wallConnector = new TeslaWallConnectorImpl("192.0.2.1", httpClientFactory);
        wallConnector.start();
    }

    @AfterEach
    void tearDown() {
        if (wallConnector != null) {
            wallConnector.stop();
        }
    }

    @Test
    void getVitals_readsTheVitalsOfTheConfiguredHost() {
        List<Request> requests = stubCalls(client, request -> response(request, OK_200, "{\"evse_state\": 11}"));

        CompletableFuture<TeslaWallConnectorVitals> vitals = wallConnector.getVitals();

        assertThat(vitals).succeedsWithin(Duration.ZERO).returns(EvseState.CHARGING, TeslaWallConnectorVitals::evsState);
        assertThat(requests).singleElement().extracting(request -> request.url().toString()).isEqualTo("http://192.0.2.1/api/1/vitals");
    }

    @Test
    void callAfterStop_returnsAFutureThatNeverCompletes() {
        wallConnector.stop();

        assertThat(wallConnector.getVitals()).isNotDone();
    }
}
