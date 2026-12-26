package net.yudichev.jiotty.connector.octopusenergy;

import com.fasterxml.jackson.databind.JsonNode;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.backoff.RecordingRetryableOperationExecutor;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.misc.RecordingUpstreamHealthHandler;
import net.yudichev.jiotty.common.misc.UpstreamGoneException;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpClientFactoryImpl;
import net.yudichev.jiotty.common.rest.HttpRequestMetricTags;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.LoopbackHttpServer;
import net.yudichev.jiotty.common.rest.OkHttpStubs.PendingCall;
import net.yudichev.jiotty.common.rest.RestClients;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.testutil.LogCapture;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import org.apache.logging.log4j.Level;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.assertj.core.api.ListAssert;
import org.assertj.core.groups.Tuple;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.base.Throwables.getCausalChain;
import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static java.util.Objects.requireNonNull;
import static java.util.stream.Collectors.joining;
import static net.yudichev.jiotty.common.lang.Closeable.closeIfNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.findInCausalChain;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_GATEWAY_502;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.HttpStatuses.FORBIDDEN_403;
import static net.yudichev.jiotty.common.rest.HttpStatuses.GONE_410;
import static net.yudichev.jiotty.common.rest.HttpStatuses.INTERNAL_SERVER_ERROR_500;
import static net.yudichev.jiotty.common.rest.HttpStatuses.MOVED_PERMANENTLY_301;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NOT_FOUND_404;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NO_CONTENT_204;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.PERMANENT_REDIRECT_308;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.bodyOf;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubDeferredCalls;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.ACCOUNT_NUMBER_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.AFTER_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.API_KEY_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.BEFORE_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.DEVICES_FIELD;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.END_AT_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.MPAN_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.READINGS_FIELD;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.START_AT_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.TOKEN_FIELD;
import static net.yudichev.jiotty.connector.octopusenergy.OctopusApiMetricsTest.assertOnlyAddressCheckOutcome;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.jupiter.api.Named.named;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;

@ExtendWith(MockitoExtension.class)
class OctopusEnergyImplTest {
    private static final String ACCOUNT_ID = "A-12345678";
    private static final String ACCOUNT_URL = OctopusEnergyImpl.accountUrl(ACCOUNT_ID);
    private static final Instant PRODUCTS_AVAILABLE_AT = Instant.parse("2024-08-31T23:00:00Z");
    private static final String PRODUCTS_URL = OctopusEnergyImpl.productsUrl(PRODUCTS_AVAILABLE_AT);
    /// The shape of the 410 body that Octopus sent once it had moved the products listing to another host.
    private static final String DOMAIN_MIGRATED_BODY = """
                                                       {"errors": [{"message": "This API address has changed.",
                                                                    "extensions": {"errorType": "DOMAIN_MIGRATED", "newUrl": "https://api.example/v1/"}}]}
                                                       """;

    /// A product of Octopus' product listing, with its `self` link as the one format argument.
    private static final String PRODUCT_WITH_SELF_LINK = """
                                                         {"code": "AGILE-24-10-01", "display_name": "Agile Octopus",
                                                          "full_name": "Agile Octopus October 2024 v1",
                                                          "available_from": "2024-10-01T00:00:00Z", "available_to": null,
                                                          "brand": "OCTOPUS_ENERGY",
                                                          "links": [{"href": "%s", "method": "GET", "rel": "self"}]}
                                                         """;

    private static final Instant NOW = Instant.parse("2026-12-03T13:00:00Z");
    private static final String API_KEY = "sk_live_graphqlkey";
    private static final String MPAN = "9999999999999";
    /// The form of Octopus' GraphQL date-times, such as `2026-12-03T22:30:00+00:00`.
    private static final DateTimeFormatter OCTOPUS_DATE_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ssxxx");
    /// The GraphQL fields that [OctopusEnergyImpl] queries. [#graphQlFieldOf] returns the one of these fields that the query of a request selects.
    private static final List<String> GRAPHQL_FIELDS = List.of(TOKEN_FIELD, READINGS_FIELD, DEVICES_FIELD);
    private static final GraphQlAnswer DEVICES_ANSWER = new GraphQlAnswer(OK_200, """
                                                                                  {"data": {"devices": [{"deviceType": "ELECTRIC_VEHICLES",
                                                                                    "status": {"isSuspended": false,
                                                                                               "currentState": "SMART_CONTROL_IN_PROGRESS"}}]}}
                                                                                  """);
    private static final Instant READINGS_FROM = Instant.parse("2026-12-03T22:00:00Z");
    private static final Instant READINGS_LAST_SLOT_START = Instant.parse("2026-12-03T22:30:00Z");
    private static final Instant READINGS_END = Instant.parse("2026-12-03T23:00:00Z");
    private static final String NEXT_PAGE_CURSOR = "YXJyYXljb25uZWN0aW9uOjQ5OQ==";
    private static final String PREVIOUS_PAGE_CURSOR = "YXJyYXljb25uZWN0aW9uOjA=";
    private static final GraphQlAnswer READINGS_ANSWER =
            createReadingsAnswer(null,
                                 null,
                                 createReadingNode("2026-12-03T22:00:00+00:00",
                                                   "3.083",
                                                   createCostLine("Home Low Rate", "0.493", "9.9"),
                                                   createCostLine("EV Low Rate", "1.97333", "9.9"),
                                                   createCostLine("EV Standard Rate", "0.61667", "34.4638")),
                                 createReadingNode("2026-12-03T22:30:00+00:00",
                                                   "1.903",
                                                   createCostLine("EV Low Rate", "1.23334", "9.9"),
                                                   createCostLine("Home Low Rate", "0.66966", "9.9")));
    private static final Duration TOKEN_LIFETIME = Duration.ofHours(1);
    private static final String TOKEN = createJwt(NOW.plus(TOKEN_LIFETIME));
    private static final String RENEWED_TOKEN = createJwt(NOW.plus(TOKEN_LIFETIME.multipliedBy(2)));

    private final Map<String, List<GraphQlAnswer>> graphQlAnswersByField = new HashMap<>();
    private final Map<String, String> stubbedResponses = new HashMap<>();
    /// Overrides the default HTTP 200 for a given URL — populated by [#stubError]. Tests asserting non-2xx behaviour register the URL here and in
    /// [#stubbedResponses] (same map, the body is the error payload).
    private final Map<String, Integer> stubbedStatuses = new HashMap<>();
    private final List<Request> requestLog = new ArrayList<>();
    private final RecordingUpstreamHealthHandler healthHandler = new RecordingUpstreamHealthHandler();
    private final RecordingRetryableOperationExecutor retryExecutor = new RecordingRetryableOperationExecutor();
    private final ListenerBackedTaskExceptionHandlerRegistry taskFailureReporter = new ListenerBackedTaskExceptionHandlerRegistry();
    /// The description of each failure that reached [#taskFailureReporter], oldest first.
    private final List<String> taskFailureDescriptions = new ArrayList<>();
    private final ProgrammableClock clock = new ProgrammableClock();
    private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
    private OkHttpClient httpClient;
    private OctopusEnergyImpl octopusEnergy;
    /// The real client that a test obtained from [OctopusEnergyImpl#createHttpClient]; `null` in a test that obtained none.
    private @Nullable OkHttpClient createdClient;
    /// The server to which a test sent real requests; `null` in a test that started no server.
    private @Nullable LoopbackHttpServer server;

    @BeforeEach
    void setUp() {
        clock.setTime(NOW);
        taskFailureReporter.addExceptionHandler((description, _) -> taskFailureDescriptions.add(description));
        // Each call delivers a fake Response from `stubbedResponses` if the request URL is registered, or stays pending. Tests opt in to delivery by calling
        // `stubGet(url, json)`; interning/eviction tests leave the map empty and their futures never complete. A request to KrakenGraphQlCalls.GRAPHQL_URL
        // gets its response from answerGraphQl, which reads what stubGraphQl set. Every Request is also recorded in `requestLog` so tests can assert headers /
        // method / URL on what was actually sent.
        httpClient = mock(OkHttpClient.class);
        stubCalls(httpClient, request -> {
            requestLog.add(request);
            String url = request.url().toString();
            if (url.equals(KrakenGraphQlCalls.GRAPHQL_URL)) {
                return answerGraphQl(request);
            }
            String body = stubbedResponses.get(url);
            return body == null ? null : response(request, stubbedStatuses.getOrDefault(url, OK_200), body);
        });
        octopusEnergy = new OctopusEnergyImpl(healthHandler,
                                              retryExecutor,
                                              taskFailureReporter,
                                              clock,
                                              clock,
                                              meterRegistry,
                                              new HttpClientFactoryImpl(Optional.empty())) {
            @Override
            OkHttpClient createHttpClient() {
                return httpClient;
            }
        };
        octopusEnergy.start();
    }

    private void stubGet(String url, String responseJson) {
        stubbedResponses.put(url, responseJson);
    }

    private void stubError(String url, int status, String body) {
        stubbedResponses.put(url, body);
        stubbedStatuses.put(url, status);
    }

    /// Replaces the error stubbed for the account with a successful empty account.
    private void stubAccountRecovered() {
        stubGet(ACCOUNT_URL, """
                             {"properties": []}
                             """);
        stubbedStatuses.remove(ACCOUNT_URL);
    }

    /// Asserts that no [Throwable#toString()] in the causal chain of `failure` contains any of `values`, and returns those strings for further assertions.
    private static ListAssert<String> assertCausalChainOmits(Throwable failure, String... values) {
        return assertThat(getCausalChain(failure).stream().map(Throwable::toString).toList()).allSatisfy(message -> assertThat(message).doesNotContain(values));
    }

    /// Asserts that the two logs captured some text and that none of it contains any of `values`, and returns that text for further assertions.
    private static ListAssert<String> assertLinesOmit(LogCapture connectorLog, LogCapture restLog, String... values) {
        return assertThat(Stream.concat(connectorLog.lines().stream(), restLog.lines().stream()).flatMap(LogCapture.CapturedLine::text).toList())
                .isNotEmpty()
                .allSatisfy(text -> assertThat(text).doesNotContain(values));
    }

    /// A [Call] for `request` whose every attempt fails with an [IOException] before a response arrives, as a dropped connection does. Its clone is
    /// itself, so a retry of it fails the same way.
    private static Call createFailingCall(Request request) {
        Call call = mock(Call.class);
        lenient().when(call.request()).thenReturn(request);
        lenient().when(call.clone()).thenReturn(call);
        lenient().doAnswer(invocation -> {
            invocation.<Callback>getArgument(0).onFailure(call, new IOException("connection reset"));
            return null;
        }).when(call).enqueue(any());
        return call;
    }

    @AfterEach
    void tearDown() {
        octopusEnergy.stop();
        if (createdClient != null) {
            RestClients.shutdown(createdClient);
        }
        closeIfNotNull(server);
    }

    @Test
    void region_sameLetter_returnsInternedInstance() {
        OctopusRegionService first = octopusEnergy.region('A');
        OctopusRegionService second = octopusEnergy.region('A');

        assertThat(second).isSameAs(first);
    }

    @Test
    void region_differentLetters_returnDifferentInstances() {
        assertThat(octopusEnergy.region('A')).isNotSameAs(octopusEnergy.region('B'));
    }

    @Test
    void region_closeEvictsFromCache_subsequentCallReturnsFreshInstance() {
        OctopusRegionService first = octopusEnergy.region('A');
        first.close();
        OctopusRegionService second = octopusEnergy.region('A');

        assertThat(second).isNotSameAs(first);
    }

    @ParameterizedTest
    @ValueSource(chars = {'Q', 'I', 'O', 'a', '0', ' '})
    void region_unknownOrSkippedLetter_throws(char letter) {
        // I and O are the deliberate gaps in the GB-DNO region set; anything outside A..P is unknown.
        assertThatThrownBy(() -> octopusEnergy.region(letter))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Unknown Octopus region letter");
    }

    @Test
    void account_sameCredentials_returnsInternedInstance() {
        OctopusAccountService first = octopusEnergy.account("A-123", "key-x");
        OctopusAccountService second = octopusEnergy.account("A-123", "key-x");

        assertThat(second).isSameAs(first);
    }

    @Test
    void account_differentAccountId_returnsDifferentInstance() {
        assertThat(octopusEnergy.account("A-111", "key-x"))
                .isNotSameAs(octopusEnergy.account("A-222", "key-x"));
    }

    @Test
    void account_differentApiKey_returnsDifferentInstance() {
        // The api-key is part of the cache key — two callers with the same accountId but different keys are distinct logical scopes.
        assertThat(octopusEnergy.account("A-123", "key-x"))
                .isNotSameAs(octopusEnergy.account("A-123", "key-y"));
    }

    @Test
    void account_closeEvictsFromCache_subsequentCallReturnsFreshInstance() {
        OctopusAccountService first = octopusEnergy.account("A-123", "key-x");
        first.close();
        OctopusAccountService second = octopusEnergy.account("A-123", "key-x");

        assertThat(second).isNotSameAs(first);
    }

    @Test
    void account_closeIsIdempotent_secondCloseIsNoOp() {
        OctopusAccountService account = octopusEnergy.account("A-123", "key-x");
        account.close();
        account.close(); // BaseIdempotentCloseable guards against double-close

        // And after both closes, the cache is clean — a fresh call gets a fresh handle.
        assertThat(octopusEnergy.account("A-123", "key-x")).isNotSameAs(account);
    }

    @Test
    void account_blankAccountId_throws() {
        assertThatThrownBy(() -> octopusEnergy.account("", "key-x"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("accountId must be non-blank");
    }

    @Test
    void account_blankApiKey_throws() {
        assertThatThrownBy(() -> octopusEnergy.account("A-123", ""))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("apiKey must be non-blank");
    }

    @Test
    void extractMpanAndMeter_emptyProperties_returnsEmptyList() {
        OctopusAccountData data = OctopusAccountData.builder().build();
        assertThat(OctopusEnergyImpl.extractMpanAndMeter(data)).isEmpty();
    }

    @Test
    void extractMpanAndMeter_noMeterPoints_returnsEmptyList() {
        OctopusAccountData data = OctopusAccountData.builder()
                                                    .addProperties(AccountProperty.builder().build())
                                                    .build();
        assertThat(OctopusEnergyImpl.extractMpanAndMeter(data)).isEmpty();
    }

    @Test
    void extractMpanAndMeter_meterPointWithNoMeters_returnsEmptyList() {
        // The Octopus API can return an electricity_meter_point with an empty `meters` array — typically for a new MPAN that's been registered but doesn't
        // yet have a physical meter associated. Should not produce a row.
        ElectricityMeterPoint mp = ElectricityMeterPoint.builder()
                                                        .setMpan("9999999999999")
                                                        .build();
        OctopusAccountData data = OctopusAccountData.builder()
                                                    .addProperties(AccountProperty.builder().addElectricityMeterPoints(mp).build())
                                                    .build();
        assertThat(OctopusEnergyImpl.extractMpanAndMeter(data)).isEmpty();
    }

    @Test
    void extractMpanAndMeter_populated_returnsCartesianFlatten() {
        // Two meter points, the first with two meters, the second with one — exercises the N×M flatten.
        Tariff tariff = Tariff.builder()
                              .setTariffCode("E-1R-AGILE-23-12-06-A")
                              .setValidFrom(Instant.parse("2020-01-01T00:00:00Z"))
                              .setValidTo(Instant.parse("2099-01-01T00:00:00Z"))
                              .build();
        ElectricityMeterPoint mp1 = ElectricityMeterPoint.builder()
                                                         .setMpan("1111111111111")
                                                         .addMeters(ElectricityMeter.builder().setSerialNumber("11AAA11111").build())
                                                         .addMeters(ElectricityMeter.builder().setSerialNumber("11AAA11112").build())
                                                         .addTariffs(tariff)
                                                         .build();
        ElectricityMeterPoint mp2 = ElectricityMeterPoint.builder()
                                                         .setMpan("2222222222222")
                                                         .addMeters(ElectricityMeter.builder().setSerialNumber("22BBB22222").build())
                                                         .build();
        OctopusAccountData data = OctopusAccountData.builder()
                                                    .addProperties(AccountProperty.builder()
                                                                                  .addElectricityMeterPoints(mp1)
                                                                                  .addElectricityMeterPoints(mp2)
                                                                                  .build())
                                                    .build();

        assertThat(OctopusEnergyImpl.extractMpanAndMeter(data)).containsExactly(
                MpanAndMeter.of("1111111111111", "11AAA11111"),
                MpanAndMeter.of("1111111111111", "11AAA11112"),
                MpanAndMeter.of("2222222222222", "22BBB22222"));
    }

    @Test
    void mpanAndMeter_toStringRedactsBothFields() {
        var pair = MpanAndMeter.of("9999999999999", "99XXX99999");
        assertThat(pair.toString())
                .doesNotContain("9999999999999")
                .doesNotContain("99XXX99999");
    }

    @Test
    void mpanAndMeter_equalityAndHashUseRealValues_soUsableAsKey() {
        // The Immutables-generated equals/hashCode use the real field values; the redacted mask only affects toString.
        assertThat(MpanAndMeter.of("9999999999999", "99XXX99999"))
                .isEqualTo(MpanAndMeter.of("9999999999999", "99XXX99999"))
                .isNotEqualTo(MpanAndMeter.of("1111111111111", "99XXX99999"));
        assertThat(List.of(MpanAndMeter.of("9999999999999", "99XXX99999")))
                .containsExactly(MpanAndMeter.of("9999999999999", "99XXX99999"));
    }

    @Test
    void listProducts_singlePage_parsesResultsAndPassesAvailableAtAsIsoInstant() {
        Instant availableAt = Instant.parse("2024-01-15T12:34:56Z");
        stubGet(OctopusEnergyImpl.BASE_URL + "/products/?available_at=2024-01-15T12:34:56Z",
                """
                {
                  "count": 2, "next": null, "previous": null,
                  "results": [
                    {"code": "AGILE-23-12-06", "display_name": "Agile Octopus", "full_name": "Octopus Agile December 2023 v1",
                     "available_from": "2023-12-06T00:00:00Z", "available_to": null,
                     "brand": "OCTOPUS_ENERGY", "links": []},
                    {"code": "GO-VAR-22-10-14", "display_name": "Octopus Go", "full_name": "Octopus Go October 2022 v1",
                     "available_from": "2022-10-14T00:00:00Z", "available_to": null,
                     "brand": "OCTOPUS_ENERGY", "links": []}
                  ]
                }
                """);

        List<Product> products = octopusEnergy.listProducts(availableAt).join();

        assertThat(products).extracting(Product::code).containsExactly("AGILE-23-12-06", "GO-VAR-22-10-14");
    }

    @Test
    void listProducts_multiPage_recursesOnNextUrlAndConcatenatesInOrder() {
        Instant availableAt = Instant.parse("2024-01-15T00:00:00Z");
        String page1Url = OctopusEnergyImpl.productsUrl(availableAt);
        String page2Url = OctopusEnergyImpl.BASE_URL + "/products/?page=2&available_at=2024-01-15T00:00:00Z";
        stubGet(page1Url, """
                          {
                            "count": 3, "next": "%s", "previous": null,
                            "results": [
                              {"code": "P1", "display_name": "One", "full_name": "Product One",
                               "available_from": "2020-01-01T00:00:00Z",
                               "available_to": null, "brand": "OCTOPUS_ENERGY", "links": []}
                            ]
                          }
                          """.formatted(page2Url));
        stubGet(page2Url, """
                          {
                            "count": 3, "next": null, "previous": "%s",
                            "results": [
                              {"code": "P2", "display_name": "Two", "full_name": "Product Two",
                               "available_from": "2020-01-01T00:00:00Z",
                               "available_to": null, "brand": "OCTOPUS_ENERGY", "links": []},
                              {"code": "P3", "display_name": "Three", "full_name": "Product Three",
                               "available_from": "2020-01-01T00:00:00Z",
                               "available_to": null, "brand": "OCTOPUS_ENERGY", "links": []}
                            ]
                          }
                          """.formatted(page1Url));

        List<Product> products = octopusEnergy.listProducts(availableAt).join();

        // Server order across page boundaries — page 1 first, then page 2.
        assertThat(products).extracting(Product::code).containsExactly("P1", "P2", "P3");
    }

    @Test
    void getProductDetails_buildsUrlFromCodeAndParsesPayload() {
        stubGet(OctopusEnergyImpl.BASE_URL + "/products/AGILE-23-12-06/",
                """
                {
                  "code": "AGILE-23-12-06",
                  "display_name": "Agile Octopus",
                  "brand": "OCTOPUS_ENERGY",
                  "available_from": "2023-12-06T00:00:00Z",
                  "available_to": null,
                  "tariffs_active_at": "2024-01-01T12:00:00Z",
                  "single_register_electricity_tariffs": {
                    "_A": {
                      "direct_debit_monthly": {
                        "code": "E-1R-AGILE-23-12-06-A",
                        "standing_charge_exc_vat": 42.5,
                        "standing_charge_inc_vat": 44.625,
                        "links": []
                      }
                    }
                  }
                }
                """);

        ProductDetails details = octopusEnergy.getProductDetails("AGILE-23-12-06").join();

        assertThat(details.code()).isEqualTo("AGILE-23-12-06");
        assertThat(details.singleRegisterElectricityTariffs())
                .hasEntrySatisfying("_A", region ->
                        assertThat(region).hasEntrySatisfying("direct_debit_monthly", v -> {
                            assertThat(v.code()).isEqualTo("E-1R-AGILE-23-12-06-A");
                            assertThat(v.standingChargeIncVat()).isEqualTo(44.625);
                        }));
    }

    @Test
    void getMpanAndMeter_drivenByAccountFutureCompletion_returnsCartesianFlatten() {
        // `account(...)` triggers the cached HTTP fetch immediately; the stub delivers the JSON synchronously so `accountFuture` completes inline.
        stubGet(ACCOUNT_URL,
                """
                {
                  "properties": [
                    {
                      "electricity_meter_points": [
                        {
                          "mpan": "1111111111111",
                          "agreements": [],
                          "meters": [
                            {"serial_number": "11AAA11111"},
                            {"serial_number": "11AAA11112"}
                          ]
                        },
                        {
                          "mpan": "2222222222222",
                          "agreements": [],
                          "meters": [{"serial_number": "22BBB22222"}]
                        }
                      ]
                    }
                  ]
                }
                """);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test_key")) {
            List<MpanAndMeter> rows = account.getMpanAndMeter().join();
            assertThat(rows).containsExactly(
                    MpanAndMeter.of("1111111111111", "11AAA11111"),
                    MpanAndMeter.of("1111111111111", "11AAA11112"),
                    MpanAndMeter.of("2222222222222", "22BBB22222"));
        }
    }

    @Test
    void getMpanAndMeter_accountWithNoProperties_returnsEmptyList() {
        stubGet(OctopusEnergyImpl.accountUrl("A-EMPTY"), """
                                                         {"properties": []}
                                                         """);

        try (OctopusAccountService account = octopusEnergy.account("A-EMPTY", "sk_test_key")) {
            assertThat(account.getMpanAndMeter().join()).isEmpty();
        }
    }

    @Test
    void getStandingCharges_buildsUrlAndParsesResults() {
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-12-31T23:59:59Z");
        stubGet(OctopusEnergyImpl.BASE_URL + "/products/AGILE-23-12-06/electricity-tariffs/E-1R-AGILE-23-12-06-A/standing-charges/"
                + "?page_size=" + OctopusEnergyImpl.MAX_PAGE_SIZE + "&period_from=" + from + "&period_to=" + to,
                """
                {
                  "count": 1, "next": null, "previous": null,
                  "results": [
                    {"value_exc_vat": 47.62, "value_inc_vat": 50.0,
                     "valid_from": "2024-01-01T00:00:00Z", "valid_to": "2024-12-31T23:59:59Z"}
                  ]
                }
                """);

        try (OctopusRegionService region = octopusEnergy.region('A')) {
            List<StandingCharge> charges = region.getStandingCharges("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to).join();
            assertThat(charges).singleElement().satisfies(c -> {
                assertThat(c.valueIncVat()).isEqualTo(50.0);
                assertThat(c.valueExcVat()).isEqualTo(47.62);
            });
        }
    }

    static Stream<Arguments> dayAndNightRateCalls() {
        return Stream.of(arguments("day-unit-rates", (RatesCall) OctopusRegionService::getDayUnitRates),
                         arguments("night-unit-rates", (RatesCall) OctopusRegionService::getNightUnitRates));
    }

    @ParameterizedTest
    @MethodSource("dayAndNightRateCalls")
    void getDayOrNightUnitRates_buildsUrlAndParsesResults(String endpoint, RatesCall call) {
        Instant from = Instant.parse("2026-11-21T00:00:00Z");
        Instant to = Instant.parse("2026-12-06T00:00:00Z");
        stubGet(OctopusEnergyImpl.BASE_URL + "/products/IOG-SMB-VAR-26-11-04/electricity-tariffs/E-1R-IOG-SMB-VAR-26-11-04-A/" + endpoint + "/"
                + "?page_size=" + OctopusEnergyImpl.MAX_PAGE_SIZE + "&period_from=" + from + "&period_to=" + to,
                """
                {
                  "count": 1, "next": null, "previous": null,
                  "results": [
                    {"value_exc_vat": 9.9, "value_inc_vat": 9.9,
                     "valid_from": "2026-11-05T00:00:00Z", "valid_to": null, "payment_method": null}
                  ]
                }
                """);

        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThat(call.get(region, "IOG-SMB-VAR-26-11-04", "E-1R-IOG-SMB-VAR-26-11-04-A", from, to))
                    .succeedsWithin(Duration.ZERO)
                    .satisfies(rates -> assertThat(rates).singleElement().satisfies(rate -> {
                        assertThat(rate.valueIncVat()).isEqualTo(9.9);
                        assertThat(rate.validFrom()).isEqualTo(Instant.parse("2026-11-05T00:00:00Z"));
                        assertThat(rate.validTo()).isEmpty();
                        assertThat(rate.paymentMethod()).isEmpty();
                    }));
        }
    }

    @ParameterizedTest
    @MethodSource("dayAndNightRateCalls")
    void getDayOrNightUnitRates_tariffCodeRegionMismatch_failedFuture(String endpoint, RatesCall call) {
        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThat(call.get(region,
                                "IOG-SMB-VAR-26-11-04",
                                "E-1R-IOG-SMB-VAR-26-11-04-B",
                                Instant.parse("2026-11-21T00:00:00Z"),
                                Instant.parse("2026-11-22T00:00:00Z")))
                    .describedAs(endpoint)
                    .failsWithin(Duration.ZERO)
                    .withThrowableThat()
                    .havingRootCause()
                    .isInstanceOf(IllegalArgumentException.class)
                    .withMessageContaining("is not for region A");
        }
    }

    @Test
    void getStandingCharges_tariffCodeRegionMismatch_failedFuture() {
        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThatThrownBy(() -> region.getStandingCharges("AGILE-23-12-06", "E-1R-AGILE-23-12-06-B",
                                                               Instant.parse("2024-01-01T00:00:00Z"),
                                                               Instant.parse("2024-01-02T00:00:00Z")).join())
                    .hasRootCauseInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("is not for region A");
        }
    }

    @Test
    void getConsumption_singlePage_returnsRowsInOrder() {
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T01:00:00Z");
        stubGet(OctopusEnergyImpl.BASE_URL + "/electricity-meter-points/9999999999999/meters/99XXX99999/consumption/"
                + "?page_size=" + OctopusEnergyImpl.MAX_PAGE_SIZE + "&period_from=" + from + "&period_to=" + to,
                """
                {
                  "count": 2, "next": null, "previous": null,
                  "results": [
                    {"consumption": 0.345, "interval_start": "2024-01-15T00:00:00Z", "interval_end": "2024-01-15T00:30:00Z"},
                    {"consumption": 0.422, "interval_start": "2024-01-15T00:30:00Z", "interval_end": "2024-01-15T01:00:00Z"}
                  ]
                }
                """);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test_consumption")) {
            List<ConsumptionRow> rows = account.getConsumption("9999999999999", "99XXX99999", from, to).join();
            assertThat(rows).extracting(ConsumptionRow::consumption).containsExactly(0.345, 0.422);
        }
    }

    @Test
    void getConsumption_multiPage_concatenatesInServerOrder() {
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T02:00:00Z");
        String page1 = OctopusEnergyImpl.consumptionUrl("9999999999999", "99XXX99999", from, to);
        String page2 = OctopusEnergyImpl.BASE_URL + "/.../consumption/?page=2";
        stubGet(page1, """
                       {"count": 4, "next": "%s", "previous": null,
                        "results": [
                          {"consumption": 0.1, "interval_start": "2024-01-15T00:00:00Z", "interval_end": "2024-01-15T00:30:00Z"},
                          {"consumption": 0.2, "interval_start": "2024-01-15T00:30:00Z", "interval_end": "2024-01-15T01:00:00Z"}
                        ]}
                       """.formatted(page2));
        stubGet(page2, """
                       {"count": 4, "next": null, "previous": "%s",
                        "results": [
                          {"consumption": 0.3, "interval_start": "2024-01-15T01:00:00Z", "interval_end": "2024-01-15T01:30:00Z"},
                          {"consumption": 0.4, "interval_start": "2024-01-15T01:30:00Z", "interval_end": "2024-01-15T02:00:00Z"}
                        ]}
                       """.formatted(page1));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test_consumption")) {
            List<ConsumptionRow> rows = account.getConsumption("9999999999999", "99XXX99999", from, to).join();
            assertThat(rows).extracting(ConsumptionRow::consumption).containsExactly(0.1, 0.2, 0.3, 0.4);
        }
    }

    @Test
    void getConsumption_attachesBasicAuthorizationHeader() {
        // The consumption endpoint is account-scoped — every page request must carry the Basic-auth header derived from the api key.
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T00:30:00Z");
        stubGet(OctopusEnergyImpl.consumptionUrl("9999999999999", "99XXX99999", from, to), """
                                                                                           {"count": 0, "next": null, "previous": null, "results": []}
                                                                                           """);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test_authcheck")) {
            assertThat(account.getConsumption("9999999999999", "99XXX99999", from, to)).succeedsWithin(Duration.ZERO);
        }

        // Find the consumption request among everything sent.
        Request consumptionRequest = requestLog.stream()
                                               .filter(r -> r.url().toString().startsWith(OctopusEnergyImpl.BASE_URL + "/electricity-meter-points/"))
                                               .findFirst()
                                               .orElseThrow();
        assertThat(consumptionRequest.header(AUTHORIZATION)).startsWith("Basic ");
        // The max page size is requested so a long range comes back in as few round-trips as possible (a year of half-hourly data in one page, not ~176).
        assertThat(consumptionRequest.url().toString()).contains("page_size=" + OctopusEnergyImpl.MAX_PAGE_SIZE);
    }

    @Test
    void getConsumption_blankMpan_throws() {
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test_key")) {
            assertThatThrownBy(() -> account.getConsumption("", "99XXX99999",
                                                            Instant.parse("2024-01-15T00:00:00Z"),
                                                            Instant.parse("2024-01-15T01:00:00Z")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("mpan must be non-blank");
        }
    }

    @Test
    void getConsumption_blankMeterSerial_throws() {
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test_key")) {
            assertThatThrownBy(() -> account.getConsumption("9999999999999", "",
                                                            Instant.parse("2024-01-15T00:00:00Z"),
                                                            Instant.parse("2024-01-15T01:00:00Z")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("meterSerial must be non-blank");
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {UNAUTHORIZED_401, FORBIDDEN_403})
    void accountFetch_4xxAuth_transitionsAuthStateToPermanentFailure(int status) {
        stubError(ACCOUNT_URL, status, "{\"detail\":\"unauthorised\"}");
        List<AuthState> observed = new ArrayList<>();

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_bad")) {
            account.subscribeToAuthState(observed::add);
            assertThat(account.getAccount()).isCompletedExceptionally();
        }

        assertThat(observed).last(InstanceOfAssertFactories.type(AuthState.PermanentFailure.class))
                            .satisfies(failure -> assertThat(failure.description()).contains("Response code " + status));
    }

    @Test
    void accountFetch_5xx_reportsUpstreamFailure() {
        stubError(ACCOUNT_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_maybe_ok")) {
            assertThat(account.getAccount()).isCompletedExceptionally();
        }
        clock.tick();

        assertThat(healthHandler.failures()).singleElement().satisfies(f -> assertThat(f).contains("Response code 503"));
        assertThat(healthHandler.successCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(ints = {UNAUTHORIZED_401, FORBIDDEN_403})
    void accountFetch_4xxAuth_reportsNoUpstreamFailure(int status) {
        // The API answered — these credentials are bad, which is this account's problem, not an outage every other account shares.
        stubError(ACCOUNT_URL, status, "{\"detail\":\"unauthorised\"}");

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_bad")) {
            assertThat(account.getAccount()).isCompletedExceptionally();
        }
        clock.tick();

        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void regionRatesFetch_5xx_reportsUpstreamFailure() {
        // The unauthenticated rates path must observe the API's health just like the authenticated one — a 502 here is the same outage.
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-02T00:00:00Z");
        stubError(OctopusEnergyImpl.tariffChargesUrl("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", OctopusEnergyImpl.STANDARD_UNIT_RATES_PATH, from, to),
                  BAD_GATEWAY_502,
                  "{\"detail\":\"bad gateway\"}");

        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThat(region.getStandardUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to)).isCompletedExceptionally();
        }
        clock.tick();

        assertThat(healthHandler.failures()).singleElement().satisfies(f -> assertThat(f).contains("Response code 502"));
        assertThat(healthHandler.successCount()).isZero();
    }

    @Test
    void regionRatesFetch_success_reportsUpstreamHealthy() {
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-02T00:00:00Z");
        stubGet(OctopusEnergyImpl.tariffChargesUrl("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", OctopusEnergyImpl.STANDARD_UNIT_RATES_PATH, from, to),
                """
                {"count": 0, "next": null, "previous": null, "results": []}
                """);

        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThat(region.getStandardUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to)).succeedsWithin(Duration.ZERO);
        }
        clock.tick();

        assertThat(healthHandler.successCount()).isPositive();
        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void regionRatesFetch_tariffRegionMismatch_reportsNothing() {
        // The mismatch is the caller's bug — no request reached the API, so there is no verdict on its health either way.
        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThat(region.getStandardUnitRates("AGILE-23-12-06",
                                                   "E-1R-AGILE-23-12-06-B",
                                                   Instant.parse("2024-01-01T00:00:00Z"),
                                                   Instant.parse("2024-01-02T00:00:00Z"))).isCompletedExceptionally();
        }
        clock.tick();

        assertThat(healthHandler.failures()).isEmpty();
        assertThat(healthHandler.successCount()).isZero();
    }

    @Test
    void listProducts_5xx_reportsUpstreamFailure() {
        stubError(PRODUCTS_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");

        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).isCompletedExceptionally();
        clock.tick();

        assertThat(healthHandler.failures()).singleElement().satisfies(f -> assertThat(f).contains("Response code 503"));
    }

    @Test
    void listProducts_404_reportsNoUpstreamFailure() {
        stubError(PRODUCTS_URL, NOT_FOUND_404, "{\"detail\":\"not found\"}");

        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).isCompletedExceptionally();
        clock.tick();

        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void listProducts_gone_failsAsUpstreamGoneAndReportsTheUpstreamFailure() {
        stubError(PRODUCTS_URL, GONE_410, DOMAIN_MIGRATED_BODY);

        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).failsWithin(Duration.ZERO)
                                                                     .withThrowableThat()
                                                                     .satisfies(failure -> assertThat(getCausalChain(failure))
                                                                             .hasAtLeastOneElementOfType(UpstreamGoneException.class));
        clock.tick();

        assertThat(healthHandler.failures()).singleElement().satisfies(f -> assertThat(f).contains("Octopus answered 410 to list Octopus products"));
    }

    @Test
    void getConsumption_gone_reportsTheUpstreamFailureWithoutTheBodyOrIdentifiers() {
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T00:30:00Z");
        stubError(OctopusEnergyImpl.consumptionUrl("9999999999999", "99XXX99999", from, to),
                  GONE_410,
                  "{\"detail\":\"meter 99XXX99999 moved\"}");

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_gone")) {
            assertThat(account.getConsumption("9999999999999", "99XXX99999", from, to)).isCompletedExceptionally();
        }
        clock.tick();

        assertThat(healthHandler.failures()).singleElement()
                                            .satisfies(failure -> assertThat(failure).contains("Octopus answered 410 to get Octopus consumption")
                                                                                     .doesNotContain("9999999999999", "99XXX99999", "moved"));
    }

    @Test
    void goneOperation_staysUnhealthyUntilThatOperationSucceeds() {
        stubError(PRODUCTS_URL, GONE_410, DOMAIN_MIGRATED_BODY);
        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).isCompletedExceptionally();
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-02T00:00:00Z");
        stubGet(OctopusEnergyImpl.tariffChargesUrl("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", OctopusEnergyImpl.STANDARD_UNIT_RATES_PATH, from, to),
                """
                {"count": 0, "next": null, "previous": null, "results": []}
                """);

        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThat(region.getStandardUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to)).succeedsWithin(Duration.ZERO);
        }
        clock.tick();

        assertThat(healthHandler.successCount()).isZero();

        stubbedStatuses.remove(PRODUCTS_URL);
        stubGet(PRODUCTS_URL, """
                              {"count": 0, "next": null, "previous": null, "results": []}
                              """);
        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).succeedsWithin(Duration.ZERO);
        clock.tick();

        assertThat(healthHandler.successCount()).isEqualTo(1);
    }

    @Test
    void transientOutage_isRecoveredByTheSuccessOfAnotherOperation() {
        stubError(PRODUCTS_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");
        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).isCompletedExceptionally();
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-02T00:00:00Z");
        stubGet(OctopusEnergyImpl.tariffChargesUrl("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", OctopusEnergyImpl.STANDARD_UNIT_RATES_PATH, from, to),
                """
                {"count": 0, "next": null, "previous": null, "results": []}
                """);

        try (OctopusRegionService region = octopusEnergy.region('A')) {
            assertThat(region.getStandardUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to)).succeedsWithin(Duration.ZERO);
        }
        clock.tick();

        assertThat(healthHandler.failures()).hasSize(1);
        assertThat(healthHandler.successCount()).isEqualTo(1);
    }

    @Test
    void listProducts_isSentToTheOegbKrakenHost() {
        stubGet(PRODUCTS_URL, """
                              {"count": 0, "next": null, "previous": null, "results": []}
                              """);

        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).succeedsWithin(Duration.ZERO);

        assertThat(requestLog).singleElement().satisfies(request -> assertThat(request.url().host()).isEqualTo("api.oegb-kraken.energy"));
    }

    @Test
    void listProducts_nextPageOnAnotherHost_isFetchedFromTheApiHost() {
        stubGet(PRODUCTS_URL, """
                              {"count": 1, "next": "https://elsewhere.example/v1/products/?page=2", "previous": null, "results": []}
                              """);
        stubGet(OctopusEnergyImpl.BASE_URL + "/products/?page=2", """
                                                                  {"count": 1, "next": null, "previous": null,
                                                                   "results": [{"code": "P2", "display_name": "Two", "full_name": "Product Two",
                                                                                "available_from": "2020-01-01T00:00:00Z",
                                                                                "available_to": null, "brand": "OCTOPUS_ENERGY", "links": []}]}
                                                                  """);

        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).succeedsWithin(Duration.ZERO)
                                                                     .asInstanceOf(InstanceOfAssertFactories.list(Product.class))
                                                                     .extracting(Product::code)
                                                                     .containsExactly("P2");
        assertThat(requestLog).noneSatisfy(request -> assertThat(request.url().host()).isEqualTo("elsewhere.example"));
    }

    @Test
    void getConsumption_nextPageOnAnotherHost_sendsTheCredentialsOnlyToTheApiHost() {
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T01:00:00Z");
        stubGet(OctopusEnergyImpl.consumptionUrl("9999999999999", "99XXX99999", from, to),
                """
                {"count": 2, "next": "https://elsewhere.example/v1/consumption/?page=2", "previous": null,
                 "results": [{"consumption": 0.1, "interval_start": "2024-01-15T00:00:00Z", "interval_end": "2024-01-15T00:30:00Z"}]}
                """);
        stubGet(OctopusEnergyImpl.BASE_URL + "/consumption/?page=2", """
                                                                     {"count": 2, "next": null, "previous": null,
                                                                      "results": [{"consumption": 0.2, "interval_start": "2024-01-15T00:30:00Z",
                                                                                   "interval_end": "2024-01-15T01:00:00Z"}]}
                                                                     """);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_pinned")) {
            assertThat(account.getConsumption("9999999999999", "99XXX99999", from, to)).succeedsWithin(Duration.ZERO)
                                                                                       .asInstanceOf(InstanceOfAssertFactories.list(ConsumptionRow.class))
                                                                                       .extracting(ConsumptionRow::consumption)
                                                                                       .containsExactly(0.1, 0.2);
        }

        assertThat(requestLog).filteredOn(request -> request.header(AUTHORIZATION) != null)
                              .hasSize(2)
                              .allSatisfy(request -> assertThat(request.url().host()).isEqualTo(HttpUrl.get(OctopusEnergyImpl.BASE_URL).host()));
    }

    @Test
    void listProducts_malformedNextUrl_failsTheCallWithoutReportingTheUpstream() {
        stubGet(PRODUCTS_URL, """
                              {"count": 1, "next": "not a url", "previous": null, "results": []}
                              """);

        assertThat(octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT)).isCompletedExceptionally();
        clock.tick();

        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void accountFetch_success_reportsUpstreamHealthy() {
        stubGet(ACCOUNT_URL, """
                             {"properties": []}
                             """);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_ok")) {
            assertThat(account.getAccount()).succeedsWithin(Duration.ZERO);
        }
        clock.tick();

        assertThat(healthHandler.successCount()).isPositive();
        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void accountFetch_5xx_leavesAuthStateAsInitialisingTransientFailure() {
        // Server errors and network problems aren't proof that the api key is bad — the bound auth state should stay transient so a retry can recover.
        stubError(ACCOUNT_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");
        List<AuthState> observed = new ArrayList<>();

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_maybe_ok")) {
            account.subscribeToAuthState(observed::add);
            assertThat(account.getAccount()).isCompletedExceptionally();
        }

        assertThat(observed).last().isInstanceOf(AuthState.TransientFailure.class);
    }

    @Test
    void accountFetch_success_transitionsAuthStateToSuccess() {
        stubGet(ACCOUNT_URL, """
                             {"properties": []}
                             """);
        List<AuthState> observed = new ArrayList<>();

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_good")) {
            account.subscribeToAuthState(observed::add);
            assertThat(account.getAccount()).succeedsWithin(Duration.ZERO);
        }

        assertThat(observed).last().isInstanceOf(AuthState.Success.class);
    }

    @Test
    void getAccount_afterACompletedFetch_fetchesTheAccountAgain() {
        stubError(ACCOUNT_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_refetch")) {
            assertThat(account.getAccount()).isCompletedExceptionally();
            stubAccountRecovered();

            assertThat(account.getAccount()).succeedsWithin(Duration.ZERO).satisfies(data -> assertThat(data.properties()).isEmpty());
        }

        assertThat(requestLog).filteredOn(request -> request.url().toString().equals(ACCOUNT_URL)).hasSize(2);
    }

    @Test
    void getAccount_successAfterAFailedFirstFetch_movesAuthStateToSuccess() {
        stubError(ACCOUNT_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");
        List<AuthState> authStates = new ArrayList<>();

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_recovering")) {
            account.subscribeToAuthState(authStates::add);
            assertThat(account.getAccount()).isCompletedExceptionally();
            stubAccountRecovered();
            assertThat(account.getAccount()).succeedsWithin(Duration.ZERO);
        }

        assertThat(authStates).first().isInstanceOf(AuthState.TransientFailure.class);
        assertThat(authStates).last().isInstanceOf(AuthState.Success.class);
    }

    @Test
    void accountFetch_unparseableResponse_keepsTheAccountBodyAndIdentifiersOutOfTheFailureAndTheLog() {
        stubGet(ACCOUNT_URL,
                """
                {"properties": [{"address_line_1": "1 EXAMPLE STREET", "postcode": "ZZ99 9ZZ",
                  "electricity_meter_points": [{"mpan": "9999999999999", "meters": [{"serial_number": "99XXX99999"}],
                                                "agreements": [{"tariff_code": "E-1R-VAR-22-11-01-A", "valid_to": null}]}],
                  "gas_meter_points": [{"mprn": "8888888888", "meters": [{"serial_number": "G4A88888888888"}]}]}]}
                """);
        String[] personalValues = {"EXAMPLE STREET", "ZZ99 9ZZ", "9999999999999", "99XXX99999", "8888888888", "G4A88888888888"};

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG);
             LogCapture restLog = LogCapture.capture(RestClients.class, Level.DEBUG);
             OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_parse")) {
            assertThat(account.getAccount()).failsWithin(Duration.ZERO)
                                            .withThrowableThat()
                                            .satisfies(failure -> assertCausalChainOmits(failure, ACCOUNT_ID).allSatisfy(
                                                    message -> assertThat(message).doesNotContain(personalValues)));
            assertLinesOmit(connectorLog, restLog, ACCOUNT_ID).allSatisfy(text -> assertThat(text).doesNotContain(personalValues));
        }
    }

    @Test
    void accountFetch_networkFailure_keepsTheAccountIdOutOfTheFailure() {
        lenient().doAnswer(invocation -> createFailingCall(invocation.getArgument(0))).when(httpClient).newCall(any());

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_offline")) {
            assertThat(account.getAccount()).failsWithin(Duration.ZERO)
                                            .withThrowableThat()
                                            .satisfies(failure -> assertCausalChainOmits(failure, ACCOUNT_ID).anySatisfy(
                                                    message -> assertThat(message).contains("/accounts/***")));
        }
        clock.tick();

        assertThat(healthHandler.failures()).singleElement()
                                            .satisfies(failure -> assertThat(failure).contains("/accounts/***").doesNotContain(ACCOUNT_ID));
    }

    @Test
    void getConsumption_unparseablePage_keepsTheReadingsAndIdentifiersOutOfTheFailureAndTheLog() {
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T00:30:00Z");
        stubGet(OctopusEnergyImpl.consumptionUrl("9999999999999", "99XXX99999", from, to),
                """
                {"count": 1, "next": null, "results": [{"consumption": 0.345678, "interval_start": "not an instant"}]}
                """);

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG);
             LogCapture restLog = LogCapture.capture(RestClients.class, Level.DEBUG);
             OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_parse")) {
            assertThat(account.getConsumption("9999999999999", "99XXX99999", from, to))
                    .failsWithin(Duration.ZERO)
                    .withThrowableThat()
                    .satisfies(failure -> assertCausalChainOmits(failure, "0.345678", "9999999999999", "99XXX99999"));
            assertLinesOmit(connectorLog, restLog, "0.345678", "9999999999999", "99XXX99999");
        }
    }

    @Test
    void authState_consecutiveSameTypeOutcomes_areDeduped_subscriberOnlySeesTypeTransitions() {
        // Account fetch succeeds → Success. Then two more successful authed calls (consumption) → no extra Success notifications. Then 401 → PermanentFailure
        // notification. Then another 401 → no extra PermanentFailure notification.
        stubGet(ACCOUNT_URL, """
                             {"properties": []}
                             """);
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T01:00:00Z");
        String okUrl = OctopusEnergyImpl.consumptionUrl("9999999999999", "99XXX99999", from, to);
        stubGet(okUrl, """
                       {"count": 0, "next": null, "previous": null, "results": []}
                       """);

        List<AuthState> observed = new ArrayList<>();
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_dedupe")) {
            // The stubbed account fetch completes synchronously and succeeds, so the subscription's first observed state is AuthState.Success.
            assertThat(account.getAccount()).succeedsWithin(Duration.ZERO);
            account.subscribeToAuthState(observed::add);

            // Two more successful authed calls; if dedupe works, no extra Success notifications.
            account.getConsumption("9999999999999", "99XXX99999", from, to).join();
            account.getConsumption("9999999999999", "99XXX99999", from, to).join();
            assertThat(observed).hasSize(1).first().isInstanceOf(AuthState.Success.class);

            // First 401 → PermanentFailure notification.
            stubError(okUrl, UNAUTHORIZED_401, "{\"detail\":\"revoked\"}");
            assertThatThrownBy(() -> account.getConsumption("9999999999999", "99XXX99999", from, to).join()).isNotNull();
            assertThat(observed).hasSize(2);
            assertThat(observed.get(1)).isInstanceOf(AuthState.PermanentFailure.class);

            // Second 401 → no extra PermanentFailure notification (same type, deduped).
            assertThatThrownBy(() -> account.getConsumption("9999999999999", "99XXX99999", from, to).join()).isNotNull();
            assertThat(observed).hasSize(2);
        }
    }

    @Test
    void getConsumption_401_transitionsAuthStateToPermanentFailure() {
        // The account fetch succeeds, but the key is later revoked — the first authenticated call after revocation fails 401 and must flip the auth state.
        // This pins down that a call other than the account fetch moves the auth state too.
        stubGet(ACCOUNT_URL, """
                             {"properties": []}
                             """);
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T01:00:00Z");
        stubError(OctopusEnergyImpl.consumptionUrl("9999999999999", "99XXX99999", from, to), UNAUTHORIZED_401, "{\"detail\":\"revoked\"}");

        List<AuthState> observed = new ArrayList<>();
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_revoked")) {
            account.subscribeToAuthState(observed::add);
            assertThat(account.getAccount()).succeedsWithin(Duration.ZERO);
            assertThatThrownBy(() -> account.getConsumption("9999999999999", "99XXX99999", from, to).join())
                    .hasCauseInstanceOf(HttpResponseException.class);
        }

        // We see Success first (from the account fetch), then PermanentFailure (from the revoked consumption call).
        assertThat(observed.subList(observed.size() - 2, observed.size()))
                .satisfiesExactly(first -> assertThat(first).isInstanceOf(AuthState.Success.class),
                                  second -> assertThat(second).isInstanceOf(AuthState.PermanentFailure.class));
    }

    @Test
    void everyCallPath_routesThroughTheRetryExecutor() {
        // The retry executor sits between every raw call and the health handler, so a transient outage recovers inside the retry loop instead of flipping the
        // health handler per attempt. This pins down that no call path bypasses it.
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-02T00:00:00Z");

        octopusEnergy.listProducts(from);
        octopusEnergy.getProductDetails("AGILE-23-12-06");
        try (OctopusRegionService region = octopusEnergy.region('A')) {
            region.getStandardUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to);
            region.getStandingCharges("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to);
        }
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test")) {
            account.getAccount();
            account.getConsumption("9999999999999", "99XXX99999", from, to);
        }

        assertThat(retryExecutor.operationNames())
                .describedAs("list, product details, rates, standing charges, the account fetch and consumption — six retried operations")
                .hasSize(6);
    }

    @Test
    void getCostedConsumption_readsTheReadingsAndTheirLines_withTheIdentifiersAndTheRangeAsVariablesAndTheTokenAsTheAuthorization() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, READINGS_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).succeedsWithin(Duration.ZERO)
                                .asInstanceOf(InstanceOfAssertFactories.list(CostedReading.class))
                                .satisfiesExactly(first -> {
                                                      assertThat(first.start()).isEqualTo(READINGS_FROM);
                                                      assertThat(first.kWh()).isEqualTo(3.083);
                                                      assertThat(first.lines()).extracting(CostLine::consumer, CostLine::kWh, CostLine::unitPricePence)
                                                                               .containsExactly(tuple(CostLineConsumer.HOME, 0.493, 9.9),
                                                                                                tuple(CostLineConsumer.EV, 1.97333, 9.9),
                                                                                                tuple(CostLineConsumer.EV, 0.61667, 34.4638));
                                                  },
                                                  second -> assertThat(second.start()).isEqualTo(READINGS_LAST_SLOT_START));
        }

        assertThat(graphQlRequests(TOKEN_FIELD)).singleElement().satisfies(request -> {
            assertThat(request.header(AUTHORIZATION)).isNull();
            JsonNode body = Json.parse(bodyOf(request));
            assertThat(body.path("variables").path(API_KEY_VARIABLE).asText()).isEqualTo(API_KEY);
            assertThat(body.path("query").asText()).doesNotContain(API_KEY);
        });
        assertThat(graphQlRequests(READINGS_FIELD)).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("POST");
            assertThat(request.header(AUTHORIZATION)).isEqualTo(TOKEN);
            JsonNode body = Json.parse(bodyOf(request));
            JsonNode variables = body.path("variables");
            assertThat(variables.path(ACCOUNT_NUMBER_VARIABLE).asText()).isEqualTo(ACCOUNT_ID);
            assertThat(variables.path(MPAN_VARIABLE).asText()).isEqualTo(MPAN);
            assertThat(variables.path(START_AT_VARIABLE).asText()).isEqualTo("2026-12-03T22:00:00Z");
            assertThat(variables.path(END_AT_VARIABLE).asText()).describedAs("Octopus list the readings that start before endAt")
                                                                .isEqualTo("2026-12-03T23:00:00Z");
            assertThat(variables.has(AFTER_VARIABLE)).isFalse();
            assertThat(body.path("query").asText()).contains("first:").doesNotContain(ACCOUNT_ID, MPAN);
        });
    }

    @Test
    void getCostedConsumption_readsEveryPage_withTheCursorAsAVariable() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD,
                    createReadingsAnswer(NEXT_PAGE_CURSOR,
                                         null,
                                         createReadingNode("2026-12-03T22:00:00+00:00", "3.083", createCostLine("EV Low Rate", "3.083", "9.9"))),
                    createReadingsAnswer(null,
                                         NEXT_PAGE_CURSOR,
                                         createReadingNode("2026-12-03T22:30:00+00:00", "1.903", createCostLine("EV Low Rate", "1.903", "9.9"))));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).succeedsWithin(Duration.ZERO)
                                .asInstanceOf(InstanceOfAssertFactories.list(CostedReading.class))
                                .extracting(CostedReading::start)
                                .containsExactly(READINGS_FROM, READINGS_LAST_SLOT_START);
        }
        assertThat(graphQlRequests(READINGS_FIELD)).extracting(request -> Json.parse(bodyOf(request)).path("variables").path(AFTER_VARIABLE).asText(null))
                                                   .containsExactly(null, NEXT_PAGE_CURSOR);
    }

    @Test
    void getCostedConsumption_answerThatListsNoReadings_isEmpty() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, createReadingsAnswer(null, null));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).succeedsWithin(Duration.ZERO).asInstanceOf(InstanceOfAssertFactories.list(CostedReading.class)).isEmpty();
        }
        assertThat(graphQlRequests(READINGS_FIELD)).hasSize(1);
    }

    @ParameterizedTest
    @MethodSource
    void costedReadingsCall_blankMpan_throws(CostedReadingsCall call, @Nullable String mpan) {
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            assertThatThrownBy(() -> call.get(account, mpan)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("mpan must be non-blank");
        }
    }

    static Stream<Arguments> costedReadingsCall_blankMpan_throws() {
        return Stream.of(named("getCostedConsumption",
                               (CostedReadingsCall) (account, mpan) -> account.getCostedConsumption(mpan, READINGS_FROM, READINGS_LAST_SLOT_START)),
                         named("getLatestCostedReading",
                               (CostedReadingsCall) (account, mpan) -> account.getLatestCostedReading(mpan, READINGS_FROM, READINGS_END)))
                     .flatMap(call -> Stream.of(null, "", " ").map(mpan -> arguments(call, mpan)));
    }

    @Test
    void getCostedConsumption_lastSlotBeforeFrom_throws() {
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            assertThatThrownBy(() -> account.getCostedConsumption(MPAN, READINGS_LAST_SLOT_START, READINGS_FROM))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("lastSlotStart must not be before from");
        }
    }

    @Test
    void getLatestCostedReading_sinceNotBeforeUntil_throws() {
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            assertThatThrownBy(() -> account.getLatestCostedReading(MPAN, READINGS_END, READINGS_END))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("since must be before until");
        }
    }

    /// The latest page is read first and holds no priced reading. The page before the latest page is read next, and the result is the latest priced reading
    /// of that earlier page.
    @Test
    void getLatestCostedReading_readsBackPastTheUnpricedReadings_withTheCursorAsAVariable() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD,
                    createReadingsAnswer(null,
                                         PREVIOUS_PAGE_CURSOR,
                                         createReadingNode("2026-12-04T00:00:00+00:00", "0.4"),
                                         createReadingNode("2026-12-04T00:30:00+00:00", "0.3")),
                    createReadingsAnswer(NEXT_PAGE_CURSOR,
                                         null,
                                         createReadingNode("2026-12-03T23:00:00+00:00", "0.445", createCostLine("Home Standard Rate", "0.445", "34.4638")),
                                         createReadingNode("2026-12-03T23:30:00+00:00", "0.407", createCostLine("Home Low Rate", "0.407", "9.9"))));
        Instant since = NOW.minus(Duration.ofDays(7));
        Instant until = NOW.minus(Duration.ofDays(1));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<Optional<CostedReading>> latestReading = account.getLatestCostedReading(MPAN, since, until);
            clock.tick();

            assertThat(latestReading).succeedsWithin(Duration.ZERO)
                                     .asInstanceOf(InstanceOfAssertFactories.optional(CostedReading.class))
                                     .hasValueSatisfying(reading -> assertThat(reading.start()).isEqualTo(Instant.parse("2026-12-03T23:30:00Z")));
        }
        assertThat(graphQlRequests(READINGS_FIELD)).satisfiesExactly(latestPageRequest -> {
                                                                         JsonNode body = Json.parse(bodyOf(latestPageRequest));
                                                                         JsonNode variables = body.path("variables");
                                                                         assertThat(variables.path(MPAN_VARIABLE).asText()).isEqualTo(MPAN);
                                                                         assertThat(variables.path(START_AT_VARIABLE).asText()).isEqualTo(since.toString());
                                                                         assertThat(variables.path(END_AT_VARIABLE).asText()).isEqualTo(until.toString());
                                                                         assertThat(variables.has(BEFORE_VARIABLE)).isFalse();
                                                                         assertThat(body.path("query").asText()).contains("last:")
                                                                                                                .doesNotContain(ACCOUNT_ID, MPAN);
                                                                     },
                                                                     earlierPageRequest -> {
                                                                         JsonNode variables = Json.parse(bodyOf(earlierPageRequest)).path("variables");
                                                                         assertThat(variables.path(BEFORE_VARIABLE).asText()).isEqualTo(PREVIOUS_PAGE_CURSOR);
                                                                     });
    }

    @Test
    void getLatestCostedReading_noPricedReading_isEmpty() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, createReadingsAnswer(null, null, createReadingNode("2026-12-04T00:00:00+00:00", "0.4")));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<Optional<CostedReading>> latestReading = account.getLatestCostedReading(MPAN, NOW.minus(Duration.ofDays(3)), NOW);
            clock.tick();

            assertThat(latestReading).succeedsWithin(Duration.ZERO).asInstanceOf(InstanceOfAssertFactories.optional(CostedReading.class)).isEmpty();
        }
        assertThat(graphQlRequests(READINGS_FIELD)).hasSize(1);
    }

    @Test
    void getLatestCostedReading_recordsOneCall_taggedWithTheCallAndWindow() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, READINGS_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<Optional<CostedReading>> latestReading = account.getLatestCostedReading(MPAN, NOW.minus(Duration.ofDays(3)), NOW);
            clock.tick();

            assertThat(latestReading).succeedsWithin(Duration.ZERO);
        }
        assertThat(recordedCalls()).containsExactly(tuple(OctopusCall.LATEST_COSTED_READING.metricTagValue(),
                                                          RangeBucket.THREE_DAYS.metricTagValue(),
                                                          OctopusApiMetrics.SUCCESS_OUTCOME,
                                                          1L));
    }

    @Test
    void getSmartFlexDevices_readsTheDevices_withTheAccountNumberAsAVariableAndTheTokenAsTheAuthorization_andRecordsOneCall() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(DEVICES_FIELD, DEVICES_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<SmartFlexDeviceStatus>> devices = account.getSmartFlexDevices();
            clock.tick();

            assertThat(devices).succeedsWithin(Duration.ZERO)
                               .asInstanceOf(InstanceOfAssertFactories.list(SmartFlexDeviceStatus.class))
                               .singleElement()
                               .satisfies(device -> {
                                   assertThat(device.deviceType()).isEqualTo("ELECTRIC_VEHICLES");
                                   assertThat(device.isSuspended()).hasValue(false);
                                   assertThat(device.currentState()).hasValue("SMART_CONTROL_IN_PROGRESS");
                               });
        }
        assertThat(graphQlRequests(DEVICES_FIELD)).singleElement().satisfies(request -> {
            assertThat(request.header(AUTHORIZATION)).isEqualTo(TOKEN);
            JsonNode body = Json.parse(bodyOf(request));
            assertThat(body.path("variables").path(ACCOUNT_NUMBER_VARIABLE).asText()).isEqualTo(ACCOUNT_ID);
            assertThat(body.path("query").asText()).doesNotContain(ACCOUNT_ID);
        });
        assertThat(recordedCalls()).containsExactly(tuple(OctopusCall.DEVICES.metricTagValue(),
                                                          RangeBucket.NONE.metricTagValue(),
                                                          OctopusApiMetrics.SUCCESS_OUTCOME,
                                                          1L));
    }

    @Test
    void getSmartFlexDevices_rejectedToken_isRenewedOnce_andTheQuerySentAgain() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN), createTokenAnswer(RENEWED_TOKEN));
        stubGraphQl(DEVICES_FIELD, createErrorsAnswer(OK_200, "KT-CT-1143"), DEVICES_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<SmartFlexDeviceStatus>> devices = account.getSmartFlexDevices();
            clock.tick();

            assertThat(devices).succeedsWithin(Duration.ZERO).asInstanceOf(InstanceOfAssertFactories.list(SmartFlexDeviceStatus.class)).hasSize(1);
        }
        assertThat(graphQlRequests(DEVICES_FIELD)).extracting(request -> request.header(AUTHORIZATION)).containsExactly(TOKEN, RENEWED_TOKEN);
    }

    @Test
    void getSmartFlexDevices_keepsTheAccountNumberTheKeyAndTheTokenOutOfTheLogAndTheFailure() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(DEVICES_FIELD, DEVICES_ANSWER, createErrorsAnswer(OK_200, "KT-CT-4321"));

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG);
             LogCapture restLog = LogCapture.capture(RestClients.class, Level.DEBUG);
             OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<SmartFlexDeviceStatus>> devices = account.getSmartFlexDevices();
            clock.tick();
            assertThat(devices).succeedsWithin(Duration.ZERO);
            CompletableFuture<List<SmartFlexDeviceStatus>> refusedDevices = account.getSmartFlexDevices();
            clock.tick();

            assertThat(refusedDevices).failsWithin(Duration.ZERO)
                                      .withThrowableThat()
                                      .satisfies(failure -> {
                                          assertThat(getCausalChain(failure)).hasAtLeastOneElementOfType(KrakenGraphQlException.class);
                                          assertCausalChainOmits(failure, ACCOUNT_ID, API_KEY, TOKEN);
                                      });
            assertLinesOmit(connectorLog, restLog, ACCOUNT_ID, API_KEY, TOKEN, "SMART_CONTROL_IN_PROGRESS");
        }
    }

    @Test
    void getSmartFlexDevices_unreadableAnswer_keepsTheDevicesAndIdentifiersOutOfTheFailureAndTheLog() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(DEVICES_FIELD, new GraphQlAnswer(OK_200, """
                                                             {"data": {"devices": [{"deviceType": "HEAT_PUMPS",
                                                               "status": {"isSuspended": "sometimes", "currentState": "SMART_CONTROL_CAPABLE"}}]}}
                                                             """));

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG);
             LogCapture restLog = LogCapture.capture(RestClients.class, Level.DEBUG);
             OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<SmartFlexDeviceStatus>> devices = account.getSmartFlexDevices();
            clock.tick();

            assertThat(devices).failsWithin(Duration.ZERO)
                               .withThrowableThat()
                               .satisfies(failure -> {
                                   assertThat(getCausalChain(failure)).extracting(Throwable::getMessage)
                                                                      .anySatisfy(message -> assertThat(message).startsWith(
                                                                              "Octopus' GraphQL answer cannot be read"));
                                   assertCausalChainOmits(failure,
                                                          ACCOUNT_ID,
                                                          API_KEY,
                                                          TOKEN,
                                                          "HEAT_PUMPS",
                                                          "sometimes",
                                                          "SMART_CONTROL_CAPABLE");
                               });
            assertLinesOmit(connectorLog, restLog, ACCOUNT_ID, API_KEY, TOKEN, "HEAT_PUMPS", "sometimes", "SMART_CONTROL_CAPABLE");
        }
    }

    @Test
    void getConsumption_twoPages_recordsOneCall() {
        Instant from = Instant.parse("2024-01-15T00:00:00Z");
        Instant to = Instant.parse("2024-01-15T01:00:00Z");
        String page1 = OctopusEnergyImpl.consumptionUrl(MPAN, "99XXX99999", from, to);
        String page2 = OctopusEnergyImpl.BASE_URL + "/.../consumption/?page=2";
        stubGet(page1, """
                       {"count": 2, "next": "%s", "previous": null,
                        "results": [{"consumption": 0.1, "interval_start": "2024-01-15T00:00:00Z", "interval_end": "2024-01-15T00:30:00Z"}]}
                       """.formatted(page2));
        stubGet(page2, """
                       {"count": 2, "next": null, "previous": "%s",
                        "results": [{"consumption": 0.2, "interval_start": "2024-01-15T00:30:00Z", "interval_end": "2024-01-15T01:00:00Z"}]}
                       """.formatted(page1));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_test_consumption")) {
            assertThat(account.getConsumption(MPAN, "99XXX99999", from, to)).succeedsWithin(Duration.ZERO);
        }

        assertThat(requestLog).hasSize(2);
        assertThat(recordedCalls()).containsExactly(tuple(OctopusCall.CONSUMPTION.metricTagValue(),
                                                          RangeBucket.ONE_DAY.metricTagValue(),
                                                          OctopusApiMetrics.SUCCESS_OUTCOME,
                                                          1L));
    }

    @Test
    void getAccount_answered503_recordsAFailedCall() {
        stubError(ACCOUNT_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            assertThat(account.getAccount()).isCompletedExceptionally();
        }

        assertThat(recordedCalls()).containsExactly(tuple(OctopusCall.ACCOUNT.metricTagValue(),
                                                          RangeBucket.NONE.metricTagValue(),
                                                          OctopusApiMetrics.FAILURE_OUTCOME,
                                                          1L));
    }

    /// @return one tuple per {@value OctopusApiMetrics#CALL_TIMER_NAME} timer: its {@value OctopusApiMetrics#CALL_TAG},
    ///         {@value OctopusApiMetrics#WINDOW_TAG} and {@value OctopusApiMetrics#OUTCOME_TAG} tags and its count
    private List<Tuple> recordedCalls() {
        return meterRegistry.find(OctopusApiMetrics.CALL_TIMER_NAME)
                            .timers()
                            .stream()
                            .map(timer -> tuple(timer.getId().getTag(OctopusApiMetrics.CALL_TAG),
                                                timer.getId().getTag(OctopusApiMetrics.WINDOW_TAG),
                                                timer.getId().getTag(OctopusApiMetrics.OUTCOME_TAG),
                                                timer.count()))
                            .toList();
    }

    @Test
    void everyRequest_carriesTheCallAndWindowOfTheCallThatSentIt() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        Instant from = Instant.parse("2024-01-01T00:00:00Z");
        Instant to = Instant.parse("2024-01-04T00:00:00Z");

        octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT);
        octopusEnergy.getProductDetails("AGILE-23-12-06");
        try (OctopusRegionService region = octopusEnergy.region('A')) {
            region.getStandardUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to);
            region.getDayUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to);
            region.getNightUnitRates("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to);
            region.getStandingCharges("AGILE-23-12-06", "E-1R-AGILE-23-12-06-A", from, to);
        }
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            account.getAccount();
            account.getConsumption(MPAN, "99XXX99999", from, to);
            account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            account.getLatestCostedReading(MPAN, NOW.minus(Duration.ofDays(7)), NOW);
            clock.tick();
        }

        assertThat(requestLog).extracting(request -> request.tag(HttpRequestMetricTags.class))
                              .containsExactlyInAnyOrder(HttpRequestMetricTags.of(OctopusCall.PRODUCTS, RangeBucket.NONE),
                                                         HttpRequestMetricTags.of(OctopusCall.PRODUCT_DETAILS, RangeBucket.NONE),
                                                         HttpRequestMetricTags.of(OctopusCall.UNIT_RATES, RangeBucket.THREE_DAYS),
                                                         HttpRequestMetricTags.of(OctopusCall.DAY_UNIT_RATES, RangeBucket.THREE_DAYS),
                                                         HttpRequestMetricTags.of(OctopusCall.NIGHT_UNIT_RATES, RangeBucket.THREE_DAYS),
                                                         HttpRequestMetricTags.of(OctopusCall.STANDING_CHARGES, RangeBucket.THREE_DAYS),
                                                         HttpRequestMetricTags.of(OctopusCall.ACCOUNT, RangeBucket.NONE),
                                                         HttpRequestMetricTags.of(OctopusCall.CONSUMPTION, RangeBucket.THREE_DAYS),
                                                         HttpRequestMetricTags.of(OctopusCall.KRAKEN_TOKEN, RangeBucket.NONE),
                                                         HttpRequestMetricTags.of(OctopusCall.COSTED_CONSUMPTION, RangeBucket.ONE_DAY),
                                                         HttpRequestMetricTags.of(OctopusCall.LATEST_COSTED_READING, RangeBucket.SEVEN_DAYS));
    }

    /// Octopus responds with a 401 or a 403 to an account request when it rejects one account's API key. No other request carries that key in a header.
    @Test
    void onlyAccountRequests_carryRoutineStatuses() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));

        octopusEnergy.listProducts(PRODUCTS_AVAILABLE_AT);
        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            account.getAccount();
            account.getConsumption(MPAN, "99XXX99999", Instant.parse("2024-01-01T00:00:00Z"), Instant.parse("2024-01-04T00:00:00Z"));
            account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();
        }

        var accountRoutineStatuses = RoutineHttpStatuses.of(UNAUTHORIZED_401, FORBIDDEN_403);
        assertThat(requestLog).extracting(request -> request.tag(HttpRequestMetricTags.class), request -> request.tag(RoutineHttpStatuses.class))
                              .containsExactlyInAnyOrder(tuple(HttpRequestMetricTags.of(OctopusCall.PRODUCTS, RangeBucket.NONE), null),
                                                         tuple(HttpRequestMetricTags.of(OctopusCall.ACCOUNT, RangeBucket.NONE), accountRoutineStatuses),
                                                         tuple(HttpRequestMetricTags.of(OctopusCall.CONSUMPTION, RangeBucket.THREE_DAYS),
                                                               accountRoutineStatuses),
                                                         tuple(HttpRequestMetricTags.of(OctopusCall.KRAKEN_TOKEN, RangeBucket.NONE), null),
                                                         tuple(HttpRequestMetricTags.of(OctopusCall.COSTED_CONSUMPTION, RangeBucket.ONE_DAY), null));
    }

    @Test
    void meters_carryOnlyTheCallWindowAndOutcomeTags() {
        stubError(ACCOUNT_URL, SERVICE_UNAVAILABLE_503, "{\"detail\":\"service unavailable\"}");
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, READINGS_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            account.getAccount();
            account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();
        }

        // The tags of a meter are exported with every sample, so an account number, an MPAN or a meter serial must never be one of them.
        OctopusApiMetricsTest.assertTimersCarryOnlyTheCallWindowAndOutcomeTags(meterRegistry, 2);
    }

    @Test
    void createHttpClient_timesEachRequestWithTheServiceStatusCallAndWindowTagsOnly() {
        LoopbackHttpServer loopbackServer = LoopbackHttpServer.start().addStatusHandler("/", OK_200);
        server = loopbackServer;
        var requestMeterRegistry = new SimpleMeterRegistry();
        OkHttpClient client = createRealHttpClient(new HttpClientFactoryImpl(Optional.of(requestMeterRegistry)));
        HttpRequestMetricTags requestTags = new OctopusRequestTag(OctopusCall.ACCOUNT, RangeBucket.NONE).httpMetricTags();
        Request request = new Request.Builder().url(loopbackServer.url("/"))
                                               .tag(HttpRequestMetricTags.class, requestTags)
                                               .build();

        try (Response response = getAsUnchecked(() -> client.newCall(request).execute())) {
            assertThat(response.code()).isEqualTo(OK_200);
        }

        // The tags of a meter are exported with every sample, so no tag may hold an account number, an MPAN or a meter serial.
        assertThat(requestMeterRegistry.find(HttpClientFactory.REQUEST_TIMER_NAME).timers())
                .singleElement()
                .satisfies(timer -> assertThat(timer.getId().getTags())
                        .containsExactlyInAnyOrder(Tag.of(HttpClientFactory.SERVICE_TAG, OctopusEnergyImpl.HTTP_SERVICE),
                                                   Tag.of(HttpClientFactory.STATUS_TAG, Integer.toString(OK_200)),
                                                   Tag.of(OctopusApiMetrics.CALL_TAG, OctopusCall.ACCOUNT.metricTagValue()),
                                                   Tag.of(OctopusApiMetrics.WINDOW_TAG, RangeBucket.NONE.metricTagValue())));
    }

    @Test
    void createHttpClient_followsNoRedirect() {
        OkHttpClient client = createRealHttpClient(new HttpClientFactoryImpl(Optional.empty()));

        assertThat(client.followRedirects()).isFalse();
        assertThat(client.followSslRedirects()).isFalse();
    }

    /// Creates the connector's real HTTP client with `httpClientFactory`. [#tearDown] shuts the client down.
    private OkHttpClient createRealHttpClient(HttpClientFactory httpClientFactory) {
        var unstubbedOctopusEnergy = new OctopusEnergyImpl(healthHandler, retryExecutor, taskFailureReporter, clock, clock, meterRegistry, httpClientFactory);
        OkHttpClient client = unstubbedOctopusEnergy.createHttpClient();
        createdClient = client;
        return client;
    }

    @Test
    void accountFetch_redirected_failsAsUpstreamGone_withoutTheBodyOrTheAccountId_andLeavesTheAuthStateTransient() {
        stubError(ACCOUNT_URL, MOVED_PERMANENTLY_301, "{\"detail\":\"" + ACCOUNT_ID + " moved\"}");
        List<AuthState> observedAuthStates = new ArrayList<>();

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, "sk_moved")) {
            account.subscribeToAuthState(observedAuthStates::add);
            assertThat(account.getAccount()).failsWithin(Duration.ZERO)
                                            .withThrowableThat()
                                            .satisfies(failure -> assertThat(getCausalChain(failure))
                                                    .hasAtLeastOneElementOfType(UpstreamGoneException.class));
        }
        clock.tick();

        assertThat(healthHandler.failures()).singleElement().satisfies(failure -> assertThat(failure)
                .contains("Octopus answered 301 to " + OctopusEnergyImpl.ACCOUNT_OPERATION_NAME)
                .doesNotContain(ACCOUNT_ID, "moved\""));
        assertThat(observedAuthStates).last().isInstanceOf(AuthState.TransientFailure.class);
    }

    @Test
    void accountUrl_endsInASlash() {
        assertThat(OctopusEnergyImpl.accountUrl("A-1")).isEqualTo(OctopusEnergyImpl.BASE_URL + "/accounts/A-1/");
    }

    @Test
    void tokenRequestRedirected_failsTheQueryAsUpstreamGone() {
        stubGraphQl(TOKEN_FIELD, new GraphQlAnswer(PERMANENT_REDIRECT_308, ""));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).failsWithin(Duration.ZERO)
                                .withThrowableThat()
                                .satisfies(failure -> assertThat(getCausalChain(failure)).hasAtLeastOneElementOfType(UpstreamGoneException.class));
        }
        clock.tick();

        assertThat(healthHandler.failures()).anySatisfy(failure -> assertThat(failure).contains(
                "Octopus answered 308 to " + OctopusEnergyImpl.TOKEN_OPERATION_NAME));
    }

    @Test
    void addressCheck_isNotSentBeforeItsInitialDelay() {
        clock.advanceTimeAndTick(OctopusEnergyImpl.ADDRESS_CHECK_INITIAL_DELAY.minusNanos(1));

        assertThat(addressCheckRequests()).isEmpty();
    }

    @Test
    void addressCheck_getsTheProductListingWithoutCredentials_andRunsAgainAfterItsPeriod() {
        stubGet(OctopusEnergyImpl.PRODUCTS_URL, createProductListing(OctopusEnergyImpl.PRODUCTS_URL + "AGILE-24-10-01/"));

        runAddressCheck();
        assertThat(addressCheckRequests()).singleElement().satisfies(request -> {
            assertThat(request.method()).isEqualTo("GET");
            assertThat(request.header(AUTHORIZATION)).isNull();
        });
        clock.advanceTimeAndTick(OctopusEnergyImpl.ADDRESS_CHECK_PERIOD);

        assertThat(addressCheckRequests()).hasSize(2);
        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.MATCHES, 2);
    }

    @Test
    void addressCheck_goesThroughTheRetryExecutor() {
        runAddressCheck();

        assertThat(retryExecutor.operationNames()).containsExactly(OctopusEnergyImpl.ADDRESS_CHECK_OPERATION_NAME);
    }

    @Test
    void addressCheck_afterStop_isNotSent() {
        octopusEnergy.stop();

        runAddressCheck();

        assertThat(addressCheckRequests()).isEmpty();
    }

    @Test
    void addressCheck_everySelfLinkUnderTheApiAddress_countsMatches_andReportsNothing() {
        stubGet(OctopusEnergyImpl.PRODUCTS_URL,
                createProductListing(OctopusEnergyImpl.PRODUCTS_URL + "AGILE-24-10-01/", OctopusEnergyImpl.PRODUCTS_URL + "GO-VAR-22-10-14/"));

        runAddressCheck();

        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.MATCHES, 1);
        assertThat(healthHandler.failures()).isEmpty();
        assertThat(healthHandler.successCount()).isZero();
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://api.example/v1/products/AGILE-24-10-01/",
            "http://api.oegb-kraken.energy/v1/products/AGILE-24-10-01/",
            "https://api.oegb-kraken.energy:8443/v1/products/AGILE-24-10-01/",
            "https://api.oegb-kraken.energy/v2/products/AGILE-24-10-01/",
            "not a link"})
    void addressCheck_aSelfLinkNotUnderTheApiAddress_countsDiffers_atInfo(String movedLink) {
        stubGet(OctopusEnergyImpl.PRODUCTS_URL, createProductListing(OctopusEnergyImpl.PRODUCTS_URL + "GO-VAR-22-10-14/", movedLink));

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG)) {
            runAddressCheck();

            assertThat(connectorLog.lines()).extracting(LogCapture.CapturedLine::level).contains(Level.INFO).doesNotContain(Level.WARN, Level.ERROR);
        }
        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.DIFFERS, 1);
        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void addressCheck_linksOfAnotherRelation_areIgnored() {
        stubGet(OctopusEnergyImpl.PRODUCTS_URL, """
                                                {"count": 1, "next": null, "previous": null, "results": [
                                                  {"code": "AGILE-24-10-01", "display_name": "Agile Octopus", "full_name": "Agile Octopus October 2024 v1",
                                                   "available_from": "2024-10-01T00:00:00Z", "available_to": null, "brand": "OCTOPUS_ENERGY",
                                                   "links": [{"href": "https://api.example/elsewhere/", "method": "GET", "rel": "related"},
                                                             {"href": "%sAGILE-24-10-01/", "method": "GET", "rel": "self"}]}]}
                                                """.formatted(OctopusEnergyImpl.PRODUCTS_URL));

        runAddressCheck();

        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.MATCHES, 1);
    }

    @Test
    void addressCheck_noProductCarriesASelfLink_countsMissing() {
        stubGet(OctopusEnergyImpl.PRODUCTS_URL, createProductListing());

        runAddressCheck();

        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.MISSING, 1);
    }

    @ParameterizedTest
    @ValueSource(ints = {GONE_410, MOVED_PERMANENTLY_301})
    void addressCheck_listingMoved_countsMoved_logsTheAnswer_andReportsNothing(int status) {
        stubError(OctopusEnergyImpl.PRODUCTS_URL, status, DOMAIN_MIGRATED_BODY);

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG)) {
            runAddressCheck();

            assertThat(connectorLog.lines()).anySatisfy(line -> {
                assertThat(line.level()).isEqualTo(Level.INFO);
                assertThat(line.message()).contains("https://api.example/v1/");
            });
        }
        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.MOVED, 1);
        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void addressCheck_serverError_countsFailed_andReportsNothing() {
        stubError(OctopusEnergyImpl.PRODUCTS_URL, INTERNAL_SERVER_ERROR_500, "{\"detail\":\"server error\"}");

        runAddressCheck();

        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.FAILED, 1);
        assertThat(healthHandler.failures()).isEmpty();
        assertThat(taskFailureDescriptions).isEmpty();
    }

    @Test
    void addressCheck_ioFailure_countsFailed_andReportsNothing() {
        lenient().doAnswer(invocation -> createFailingCall(invocation.getArgument(0))).when(httpClient).newCall(any());

        runAddressCheck();

        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.FAILED, 1);
        assertThat(healthHandler.failures()).isEmpty();
        assertThat(taskFailureDescriptions).isEmpty();
    }

    @Test
    void addressCheck_failureThatIsNeitherAnAnswerNorAnIoFailure_countsFailed_andGoesToTheTaskFailureReporter() {
        // A 204 answer to the listing fails the read with neither an HTTP error nor an I/O failure, which stands in here for the failure of a bug.
        stubError(OctopusEnergyImpl.PRODUCTS_URL, NO_CONTENT_204, "");

        runAddressCheck();

        assertOnlyAddressCheckOutcome(meterRegistry, AddressCheckOutcome.FAILED, 1);
        assertThat(taskFailureDescriptions).containsExactly(OctopusEnergyImpl.ADDRESS_CHECK_OPERATION_NAME);
        assertThat(healthHandler.failures()).isEmpty();
    }

    /// Runs the first check of the API address by advancing the clock to the time of that check.
    private void runAddressCheck() {
        clock.advanceTimeAndTick(OctopusEnergyImpl.ADDRESS_CHECK_INITIAL_DELAY);
    }

    private List<Request> addressCheckRequests() {
        return requestLog.stream().filter(request -> request.url().toString().equals(OctopusEnergyImpl.PRODUCTS_URL)).toList();
    }

    /// @param selfLinks the `self` link of each product of the listing, one product per link
    private static String createProductListing(String... selfLinks) {
        return """
               {"count": %d, "next": null, "previous": null, "results": [%s]}
               """.formatted(selfLinks.length, Arrays.stream(selfLinks).map(PRODUCT_WITH_SELF_LINK::formatted).collect(joining(", ")));
    }

    @Test
    void getCostedConsumption_unparseablePage_keepsTheReadingsAndIdentifiersOutOfTheFailureAndTheLog() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD,
                    createReadingsAnswer(null,
                                         null,
                                         createReadingNode("2026-12-03T22:00:00+00:00", "3.083", createCostLine("EV Low Rate", "1.97333", "9.9")),
                                         createReadingNode("2026-12-03T22:30:00+00:00", "1.9x03", createCostLine("EV Low Rate", "1.23334", "9.9"))));

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG);
             LogCapture restLog = LogCapture.capture(RestClients.class, Level.DEBUG);
             OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).failsWithin(Duration.ZERO)
                                .withThrowableThat()
                                .satisfies(failure -> {
                                    assertThat(getCausalChain(failure)).extracting(Throwable::getMessage)
                                                                       .contains("Octopus' GraphQL answer cannot be read at "
                                                                                 + "data.account.properties[0].measurements.edges[1].node.value");
                                    assertCausalChainOmits(failure, "1.9x03", "3.083", "1.97333", "22:00", MPAN, ACCOUNT_ID);
                                });
            assertLinesOmit(connectorLog, restLog, "1.9x03", "3.083", "1.97333", "22:00", MPAN, ACCOUNT_ID);
        }
    }

    @Test
    void concurrentCalls_shareOneTokenRequest() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, READINGS_ANSWER);
        List<PendingCall> pendingCalls = stubDeferredCalls(httpClient);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            CompletableFuture<Optional<CostedReading>> latestReading = account.getLatestCostedReading(MPAN, READINGS_FROM, READINGS_END);
            clock.tick();

            assertThat(answerPendingGraphQlCalls(pendingCalls)).containsExactlyInAnyOrder(TOKEN_FIELD, READINGS_FIELD, READINGS_FIELD);
            assertThat(readings).succeedsWithin(Duration.ZERO);
            assertThat(latestReading).succeedsWithin(Duration.ZERO);
        }
    }

    @Test
    void tokenRejectedWhileItsRenewalRuns_waitsForThatRenewal() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN), createTokenAnswer(RENEWED_TOKEN));
        stubGraphQl(READINGS_FIELD, createErrorsAnswer(OK_200, "KT-CT-1139"), createErrorsAnswer(OK_200, "KT-CT-1139"), READINGS_ANSWER);
        List<PendingCall> pendingCalls = stubDeferredCalls(httpClient);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            CompletableFuture<Optional<CostedReading>> latestReading = account.getLatestCostedReading(MPAN, READINGS_FROM, READINGS_END);
            clock.tick();
            assertThat(answerPendingGraphQlCalls(pendingCalls)).containsExactlyInAnyOrder(TOKEN_FIELD, READINGS_FIELD, READINGS_FIELD);

            clock.tick();
            assertThat(pendingCalls).singleElement().satisfies(pendingCall -> assertThat(graphQlFieldOf(pendingCall.request())).isEqualTo(TOKEN_FIELD));
            PendingCall renewal = pendingCalls.removeFirst();
            renewal.respond(requireNonNull(answerGraphQl(renewal.request())));
            assertThat(pendingCalls).hasSize(2)
                                    .allSatisfy(pendingCall -> assertThat(pendingCall.request().header(AUTHORIZATION)).isEqualTo(RENEWED_TOKEN));
            assertThat(answerPendingGraphQlCalls(pendingCalls)).containsExactly(READINGS_FIELD, READINGS_FIELD);

            assertThat(readings).succeedsWithin(Duration.ZERO);
            assertThat(latestReading).succeedsWithin(Duration.ZERO);
        }
    }

    @Test
    void laterCalls_reuseTheTokenUntilTheRenewalMarginBeforeItsExpiry_andThenObtainANewOne() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN), createTokenAnswer(RENEWED_TOKEN));
        stubGraphQl(READINGS_FIELD, READINGS_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> firstReadings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.setTimeAndTick(NOW.plus(TOKEN_LIFETIME).minus(KrakenGraphQlCalls.TOKEN_RENEWAL_MARGIN).minusNanos(1));
            CompletableFuture<List<CostedReading>> secondReadings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();
            assertThat(graphQlRequests(TOKEN_FIELD)).hasSize(1);

            clock.setTimeAndTick(NOW.plus(TOKEN_LIFETIME).minus(KrakenGraphQlCalls.TOKEN_RENEWAL_MARGIN));
            CompletableFuture<List<CostedReading>> thirdReadings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(List.of(firstReadings, secondReadings, thirdReadings)).allSatisfy(readings -> assertThat(readings).succeedsWithin(Duration.ZERO));
        }
        assertThat(graphQlRequests(TOKEN_FIELD)).hasSize(2);
        assertThat(graphQlRequests(READINGS_FIELD)).extracting(request -> request.header(AUTHORIZATION))
                                                   .containsExactly(TOKEN, TOKEN, RENEWED_TOKEN);
    }

    @Test
    void failedTokenRequest_isNotReused() {
        stubGraphQl(TOKEN_FIELD, createErrorsAnswer(OK_200, "KT-CT-1139"), createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, READINGS_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> refusedReadings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();
            assertThat(refusedReadings).failsWithin(Duration.ZERO)
                                       .withThrowableThat()
                                       .satisfies(failure -> assertThat(getCausalChain(failure)).hasAtLeastOneElementOfType(KrakenGraphQlException.class));

            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();
            assertThat(readings).succeedsWithin(Duration.ZERO);
        }
        assertThat(graphQlRequests(TOKEN_FIELD)).hasSize(2);
        assertThat(graphQlRequests(READINGS_FIELD)).hasSize(1);
    }

    @ParameterizedTest
    @ValueSource(ints = {OK_200, BAD_REQUEST_400})
    void rejectedToken_isRenewedOnce_andTheQuerySentAgain(int status) {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN), createTokenAnswer(RENEWED_TOKEN));
        stubGraphQl(READINGS_FIELD, createErrorsAnswer(status, "KT-CT-1143"), READINGS_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).succeedsWithin(Duration.ZERO).asInstanceOf(InstanceOfAssertFactories.list(CostedReading.class)).hasSize(2);
        }
        assertThat(graphQlRequests(READINGS_FIELD)).extracting(request -> request.header(AUTHORIZATION)).containsExactly(TOKEN, RENEWED_TOKEN);
    }

    @Test
    void tokenRejectedAgainAfterRenewal_failsTheQuery_withoutAThirdAttempt() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN), createTokenAnswer(RENEWED_TOKEN));
        stubGraphQl(READINGS_FIELD, createErrorsAnswer(OK_200, "KT-CT-1139"));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).failsWithin(Duration.ZERO)
                                .withThrowableThat()
                                .satisfies(failure -> assertThat(findInCausalChain(failure, KrakenGraphQlException.class))
                                        .hasValueSatisfying(exception -> assertThat(exception.errorCode()).isEqualTo("KT-CT-1139")));
        }
        assertThat(graphQlRequests(TOKEN_FIELD)).hasSize(2);
        assertThat(graphQlRequests(READINGS_FIELD)).hasSize(2);
    }

    @ParameterizedTest
    @ValueSource(ints = {OK_200, BAD_REQUEST_400})
    void errorsAnswer_failsTheCallWithTheErrorCode_andReportsNoUpstreamFailure(int status) {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, createErrorsAnswer(status, "KT-CT-4321"));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).failsWithin(Duration.ZERO)
                                .withThrowableThat()
                                .satisfies(failure -> {
                                    assertThat(findInCausalChain(failure, KrakenGraphQlException.class))
                                            .hasValueSatisfying(exception -> assertThat(exception.errorCode()).isEqualTo("KT-CT-4321"));
                                    assertCausalChainOmits(failure, ACCOUNT_ID, MPAN, TOKEN, API_KEY);
                                });
        }
        clock.tick();

        assertThat(graphQlRequests(READINGS_FIELD)).hasSize(1);
        assertThat(healthHandler.failures()).isEmpty();
    }

    @Test
    void badRequestWithoutAGraphQlAnswer_failsTheCallWithTheResponse() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, new GraphQlAnswer(BAD_REQUEST_400, "<html>bad request</html>"));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).failsWithin(Duration.ZERO)
                                .withThrowableThat()
                                .satisfies(failure -> {
                                    assertThat(getCausalChain(failure)).doesNotHaveAnyElementsOfTypes(KrakenGraphQlException.class);
                                    assertThat(HttpResponseException.findIn(failure)).hasValueSatisfying(
                                            response -> assertThat(response.statusCode()).isEqualTo(BAD_REQUEST_400));
                                });
        }
    }

    @Test
    void serverError_isReportedAsAnUpstreamFailure() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, new GraphQlAnswer(SERVICE_UNAVAILABLE_503, "{\"detail\": \"service unavailable\"}"));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(readings).isCompletedExceptionally();
        }
        clock.tick();

        assertThat(healthHandler.failures()).singleElement().satisfies(failure -> assertThat(failure).contains("Response code 503"));
    }

    @Test
    void networkFailure_isReportedAsAnUpstreamFailure_withoutThePersonalValues() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD, READINGS_ANSWER);

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();
            assertThat(readings).succeedsWithin(Duration.ZERO);
            lenient().doAnswer(invocation -> createFailingCall(invocation.getArgument(0))).when(httpClient).newCall(any());
            CompletableFuture<Optional<CostedReading>> latestReading = account.getLatestCostedReading(MPAN, READINGS_FROM, READINGS_END);
            clock.tick();

            assertThat(latestReading).failsWithin(Duration.ZERO)
                                     .withThrowableThat()
                                     .satisfies(failure -> {
                                         assertThat(getCausalChain(failure)).hasAtLeastOneElementOfType(IOException.class)
                                                                            .doesNotHaveAnyElementsOfTypes(KrakenGraphQlException.class);
                                         assertCausalChainOmits(failure, ACCOUNT_ID, MPAN, API_KEY, TOKEN);
                                     });
        }
        clock.tick();

        assertThat(healthHandler.failures()).singleElement().satisfies(failure -> assertThat(failure).doesNotContain(ACCOUNT_ID, MPAN));
    }

    @Test
    void graphQlFailures_leaveTheAuthenticationStateAlone() {
        stubGet(ACCOUNT_URL, """
                             {"properties": []}
                             """);
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        List<AuthState> observedStates = new ArrayList<>();

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            account.subscribeToAuthState(observedStates::add);
            assertThat(account.getAccount()).succeedsWithin(Duration.ZERO);
            for (GraphQlAnswer failingAnswer : List.of(createErrorsAnswer(OK_200, "KT-CT-4321"),
                                                       new GraphQlAnswer(SERVICE_UNAVAILABLE_503, "{}"),
                                                       new GraphQlAnswer(UNAUTHORIZED_401, "{}"))) {
                stubGraphQl(READINGS_FIELD, failingAnswer);
                CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
                clock.tick();

                assertThat(readings).isCompletedExceptionally();
            }
        }

        assertThat(observedStates).last().isInstanceOf(AuthState.Success.class);
    }

    @Test
    void graphQlCalls_keepTheKeyTheTokenAndThePersonalValuesOutOfTheLog() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));
        stubGraphQl(READINGS_FIELD,
                    createReadingsAnswer(NEXT_PAGE_CURSOR,
                                         null,
                                         createReadingNode("2026-12-03T22:00:00+00:00", "3.083", createCostLine("EV Low Rate", "1.97333", "9.9"))),
                    READINGS_ANSWER,
                    READINGS_ANSWER,
                    createErrorsAnswer(OK_200, "KT-CT-4321"));

        try (LogCapture connectorLog = LogCapture.capture(OctopusEnergyImpl.class, Level.DEBUG);
             LogCapture restLog = LogCapture.capture(RestClients.class, Level.DEBUG);
             OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            CompletableFuture<List<CostedReading>> readings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();
            CompletableFuture<Optional<CostedReading>> latestReading = account.getLatestCostedReading(MPAN, READINGS_FROM, READINGS_END);
            clock.tick();
            assertThat(readings).succeedsWithin(Duration.ZERO);
            assertThat(latestReading).succeedsWithin(Duration.ZERO);
            CompletableFuture<List<CostedReading>> refusedReadings = account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            clock.tick();

            assertThat(refusedReadings).failsWithin(Duration.ZERO)
                                       .withThrowableThat()
                                       .satisfies(failure -> {
                                           assertThat(getCausalChain(failure)).hasAtLeastOneElementOfType(KrakenGraphQlException.class);
                                           assertCausalChainOmits(failure, ACCOUNT_ID, MPAN, API_KEY, TOKEN);
                                       });
            assertLinesOmit(connectorLog, restLog, ACCOUNT_ID, MPAN, API_KEY, TOKEN, "22:00", "22:30", "3.083", "1.97333", NEXT_PAGE_CURSOR);
        }
    }

    @Test
    void everyGraphQlCallPath_routesThroughTheRetryExecutor() {
        stubGraphQl(TOKEN_FIELD, createTokenAnswer(TOKEN));

        try (OctopusAccountService account = octopusEnergy.account(ACCOUNT_ID, API_KEY)) {
            account.getCostedConsumption(MPAN, READINGS_FROM, READINGS_LAST_SLOT_START);
            account.getLatestCostedReading(MPAN, READINGS_FROM, READINGS_END);
            account.getSmartFlexDevices();
            clock.tick();
        }

        assertThat(retryExecutor.operationNames()).containsExactlyInAnyOrder(OctopusEnergyImpl.TOKEN_OPERATION_NAME,
                                                                             OctopusEnergyImpl.COSTED_CONSUMPTION_OPERATION_NAME,
                                                                             OctopusEnergyImpl.LATEST_COSTED_READING_OPERATION_NAME,
                                                                             OctopusEnergyImpl.SMART_FLEX_DEVICES_OPERATION_NAME);
    }

    private void stubGraphQl(String field, GraphQlAnswer... answers) {
        graphQlAnswersByField.put(field, new ArrayList<>(List.of(answers)));
    }

    /// Responds to the calls in `pendingCalls`, in list order, with the answer that [#stubGraphQl] set for each call's field, until the list is empty. The
    /// list includes each call that [OctopusEnergyImpl] makes after one of these responses.
    ///
    /// @return the field of each call to which this method responded, in the order of the responses
    private List<String> answerPendingGraphQlCalls(List<PendingCall> pendingCalls) {
        List<String> answeredFields = new ArrayList<>();
        while (!pendingCalls.isEmpty()) {
            PendingCall pendingCall = pendingCalls.removeFirst();
            answeredFields.add(graphQlFieldOf(pendingCall.request()));
            pendingCall.respond(requireNonNull(answerGraphQl(pendingCall.request())));
        }
        return answeredFields;
    }

    /// Builds a response to `request` from the next answer that [#stubGraphQl] set for the GraphQL field that the query of `request` selects. Once a single
    /// answer remains, every later request for that field receives that answer.
    ///
    /// @return the response; `null`, which leaves the call pending, when no answer is set for the field
    private @Nullable Response answerGraphQl(Request request) {
        List<GraphQlAnswer> answers = graphQlAnswersByField.get(graphQlFieldOf(request));
        if (answers == null) {
            return null;
        }
        GraphQlAnswer answer = answers.size() > 1 ? answers.removeFirst() : answers.getFirst();
        return response(request, answer.status(), answer.body());
    }

    private List<Request> graphQlRequests(String field) {
        return requestLog.stream().filter(request -> request.url().toString().equals(KrakenGraphQlCalls.GRAPHQL_URL))
                         .filter(request -> graphQlFieldOf(request).equals(field))
                         .toList();
    }

    private static String graphQlFieldOf(Request request) {
        String query = Json.parse(bodyOf(request)).path("query").asText();
        return GRAPHQL_FIELDS.stream().filter(field -> query.contains(field + '(')).findFirst().orElseThrow();
    }

    private static GraphQlAnswer createTokenAnswer(String jwt) {
        return new GraphQlAnswer(OK_200, """
                                         {"data": {"obtainKrakenToken": {"token": "%s"}}}
                                         """.formatted(jwt));
    }

    /// Creates an answer with HTTP status `status` and a single error, whose message quotes [#ACCOUNT_ID] and whose `extensions.errorCode` is `errorCode`.
    private static GraphQlAnswer createErrorsAnswer(int status, String errorCode) {
        return new GraphQlAnswer(status, """
                                         {"data": null,
                                          "errors": [{"message": "Unable to read account %s", "extensions": {"errorCode": "%s"}}]}
                                         """.formatted(ACCOUNT_ID, errorCode));
    }

    /// @param nextPageCursor     the `endCursor` of a page with a next page; `null` for the last page
    /// @param previousPageCursor the `startCursor` of a page with a previous page; `null` for the first page
    /// @param nodesJson          the JSON object of each reading on the page
    private static GraphQlAnswer createReadingsAnswer(@Nullable String nextPageCursor, @Nullable String previousPageCursor, String... nodesJson) {
        return new GraphQlAnswer(OK_200, """
                                         {"data": {"account": {"properties": [{"measurements": {
                                           "pageInfo": {"hasNextPage": %s, "endCursor": %s, "hasPreviousPage": %s, "startCursor": %s},
                                           "edges": [%s]}}]}}}
                                         """.formatted(nextPageCursor != null,
                                                       createJsonString(nextPageCursor),
                                                       previousPageCursor != null,
                                                       createJsonString(previousPageCursor),
                                                       Arrays.stream(nodesJson).map(node -> "{\"node\": " + node + '}').collect(joining(", "))));
    }

    /// @param text the string to write as a JSON string; `null` for a JSON `null`
    private static String createJsonString(@Nullable String text) {
        return text == null ? "null" : '"' + text + '"';
    }

    /// @param linesJson the JSON object of each cost line of the reading
    private static String createReadingNode(String start, String kWh, String... linesJson) {
        return """
               {"value": "%s", "startAt": "%s", "endAt": "%s", "metaData": {"statistics": [%s]}}"""
                .formatted(kWh, start, OffsetDateTime.parse(start).plusMinutes(30).format(OCTOPUS_DATE_TIME), String.join(", ", linesJson));
    }

    private static String createCostLine(String label, String kWh, String unitPrice) {
        return """
               {"type": "CONSUMPTION_COST", "label": "%s", "value": "%s", "costInclTax": {"pricePerUnit": {"amount": "%s"}}}"""
                .formatted(label, kWh, unitPrice);
    }

    /// @return a JWT whose `exp` claim is `expiry`
    private static String createJwt(Instant expiry) {
        return KrakenJwts.createJwt("{\"sub\":\"kraken\",\"exp\":" + expiry.getEpochSecond() + '}');
    }

    private record GraphQlAnswer(int status, String body) {
        private GraphQlAnswer {
            checkArgument(status > 0, "status must be positive: %s", status);
            checkNotNull(body);
        }
    }

    /// One of the [OctopusRegionService] methods that read a tariff's rates.
    private interface RatesCall {
        CompletableFuture<List<StandardUnitRate>> get(OctopusRegionService region, String productCode, String tariffCode, Instant from, Instant to);
    }

    /// One of the [OctopusAccountService] methods that read the costed readings of a meter point.
    private interface CostedReadingsCall {
        /// @param mpan the MPAN of the meter point; `null` for no meter point
        // UnusedReturnValue: the one caller passes a meter point that the method rejects, so the method throws before it returns a future
        @SuppressWarnings("UnusedReturnValue")
        CompletableFuture<?> get(OctopusAccountService account, @Nullable String mpan);
    }
}
