package net.yudichev.jiotty.connector.octopusenergy;

import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.backoff.RecordingRetryableOperationExecutor;
import net.yudichev.jiotty.common.misc.RecordingUpstreamHealthHandler;
import net.yudichev.jiotty.common.misc.UpstreamGoneException;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.RestClients;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.testutil.LogCapture;
import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.apache.logging.log4j.Level;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.assertj.core.api.ListAssert;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Stream;

import static com.google.common.base.Throwables.getCausalChain;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_GATEWAY_502;
import static net.yudichev.jiotty.common.rest.HttpStatuses.FORBIDDEN_403;
import static net.yudichev.jiotty.common.rest.HttpStatuses.GONE_410;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NOT_FOUND_404;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.SERVICE_UNAVAILABLE_503;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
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

    private final Map<String, String> stubbedResponses = new HashMap<>();
    /// Overrides the default HTTP 200 for a given URL — populated by [#stubError]. Tests asserting non-2xx behaviour register the URL here and in
    /// [#stubbedResponses] (same map, the body is the error payload).
    private final Map<String, Integer> stubbedStatuses = new HashMap<>();
    private final List<Request> requestLog = new ArrayList<>();
    private final RecordingUpstreamHealthHandler healthHandler = new RecordingUpstreamHealthHandler();
    private final RecordingRetryableOperationExecutor retryExecutor = new RecordingRetryableOperationExecutor();
    private final ProgrammableClock clock = new ProgrammableClock();
    private OkHttpClient httpClient;
    private OctopusEnergyImpl octopusEnergy;

    @BeforeEach
    void setUp() {
        // Each call delivers a fake Response from `stubbedResponses` if the request URL is registered, or stays pending. Tests opt in to delivery by calling
        // `stubGet(url, json)`; interning/eviction tests leave the map empty and their futures never complete. Every Request is also recorded in `requestLog`
        // so tests can assert headers / method / URL on what was actually sent.
        httpClient = mock(OkHttpClient.class);
        stubCalls(httpClient, request -> {
            requestLog.add(request);
            String url = request.url().toString();
            String body = stubbedResponses.get(url);
            return body == null ? null : response(request, stubbedStatuses.getOrDefault(url, OK_200), body);
        });
        octopusEnergy = new OctopusEnergyImpl(healthHandler,
                                              retryExecutor,
                                              new ListenerBackedTaskExceptionHandlerRegistry(),
                                              clock) {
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
        stubGet(OctopusEnergyImpl.BASE_URL + "/accounts/A-EMPTY", """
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
        assertThat(consumptionRequest.header("Authorization")).startsWith("Basic ");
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

        assertThat(requestLog).filteredOn(request -> request.header("Authorization") != null)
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

    /// One of the [OctopusRegionService] methods that read a tariff's rates.
    private interface RatesCall {
        CompletableFuture<List<StandardUnitRate>> get(OctopusRegionService region, String productCode, String tariffCode, Instant from, Instant to);
    }
}
