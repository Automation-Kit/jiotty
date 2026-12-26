package net.yudichev.jiotty.connector.homeassistant;

import net.yudichev.jiotty.common.lang.Json;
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static net.yudichev.jiotty.common.rest.BearerTokens.BEARER_PREFIX;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.bodyOf;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class HomeAssistantClientImplTest {
    private static final String BASE_URL = "http://192.0.2.1:8123/api";
    private static final Instant FROM = Instant.parse("2026-06-01T00:00:00Z");
    private static final Instant TO = Instant.parse("2026-06-02T00:00:00Z");
    private static final HAState<HAClimateAttributes> CLIMATE_STATE = HAState.<HAClimateAttributes>builder()
                                                                             .setEntityId("climate.hall")
                                                                             .setState("heat")
                                                                             .setAttributes(HAClimateAttributes.builder().setTemperature(21.5).build())
                                                                             .setLastChanged(FROM)
                                                                             .setLastUpdated(FROM)
                                                                             .setLastReported(FROM)
                                                                             .build();

    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient httpClient;
    private @Nullable HomeAssistantClientImpl client;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(HomeAssistantClientImpl.HTTP_SERVICE)).thenReturn(httpClient);
        client = new HomeAssistantClientImpl(BASE_URL, "token", httpClientFactory);
        client.start();
    }

    @AfterEach
    void tearDown() {
        if (client != null) {
            client.stop();
        }
    }

    @Test
    void history_mapsEachEntityToItsEntriesAndSkipsAnEntityWithNone() {
        List<Request> requests = stubJson(List.of(List.of(HAHistoryEntry.builder().setEntityId("sensor.a").setState("1").setLastChanged(FROM).build(),
                                                          HAHistoryEntry.builder().setState("2").setLastChanged(FROM.plusSeconds(1)).build()),
                                                  List.of()));

        CompletableFuture<Map<String, List<HAHistoryEntry>>> history = client.history()
                                                                             .get(List.of("sensor.a", "sensor.b"), Optional.of(FROM), Optional.of(TO));

        assertThat(history).succeedsWithin(Duration.ZERO)
                           .satisfies(entriesByEntityId -> assertThat(entriesByEntityId)
                                   .hasEntrySatisfying("sensor.a", entries -> assertThat(entries).extracting(HAHistoryEntry::state).containsExactly("1", "2"))
                                   .hasSize(1));
        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.url()).hasToString(BASE_URL + "/history/period/" + FROM
                                                  + "?filter_entity_id=sensor.a%2Csensor.b&minimal_response&no_attributes&end_time=" + TO);
            assertThat(request.header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + "token");
        });
    }

    @Test
    void history_firstEntryWithoutAnEntityId_fails() {
        stubJson(List.of(List.of(HAHistoryEntry.builder().setState("1").setLastChanged(FROM).build())));

        CompletableFuture<Map<String, List<HAHistoryEntry>>> history = client.history().get(List.of("sensor.a"), Optional.empty(), Optional.empty());

        assertThat(history).failsWithin(Duration.ZERO).withThrowableThat().withMessageContaining("missing entityId");
    }

    @Test
    void logBook_returnsTheEntriesOfTheEntityInThePeriod() {
        List<HALogbookEntry> entries = List.of(HALogbookEntry.builder().setEntityId("sensor.a").setState("on").setWhen(FROM.plusSeconds(1)).build());
        List<Request> requests = stubJson(entries);

        CompletableFuture<List<HALogbookEntry>> logBook = client.logBook().get("sensor.a", Optional.of(FROM), Optional.of(TO));

        assertThat(logBook).succeedsWithin(Duration.ZERO).isEqualTo(entries);
        assertThat(requests).singleElement()
                            .extracting(Request::url)
                            .hasToString(BASE_URL + "/logbook/" + FROM + "?entity=sensor.a&end_time=" + TO);
    }

    @Test
    void buttonPress_postsTheEntityWithTheAccessToken() {
        List<Request> requests = stubJson(List.of());

        assertThat(client.button().press("reset")).succeedsWithin(Duration.ZERO);

        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.url()).hasToString(BASE_URL + "/services/button/press");
            assertThat(request.header(AUTHORIZATION)).isEqualTo(BEARER_PREFIX + "token");
            assertThat(bodyOf(request)).contains("button.reset");
        });
    }

    @Test
    void getState_parsesTheAttributesOfTheDomain() {
        List<Request> requests = stubJson(CLIMATE_STATE);

        CompletableFuture<HAState<HAClimateAttributes>> state = client.climate().getState("hall");

        assertThat(state).succeedsWithin(Duration.ZERO).isEqualTo(CLIMATE_STATE);
        assertThat(requests).singleElement().extracting(Request::url).hasToString(BASE_URL + "/states/climate.hall");
    }

    @Test
    void callService_parsesTheAttributesOfEachReturnedState() {
        stubJson(List.of(CLIMATE_STATE));

        CompletableFuture<List<HAState<HAClimateAttributes>>> states = client.climate().turnOn("hall");

        assertThat(states).succeedsWithin(Duration.ZERO).isEqualTo(List.of(CLIMATE_STATE));
    }

    @Test
    void callsAfterStop_returnFuturesThatNeverComplete() {
        HomeAssistantClientImpl client = this.client;
        client.stop();
        this.client = null;

        assertThat(client.climate().getState("hall")).isNotDone();
        assertThat(client.button().press("reset")).isNotDone();
    }

    /// Stubs the HTTP client to respond to every request with `responseBody` as JSON.
    private List<Request> stubJson(Object responseBody) {
        return stubCalls(httpClient, request -> response(request, OK_200, Json.stringify(responseBody)));
    }
}
