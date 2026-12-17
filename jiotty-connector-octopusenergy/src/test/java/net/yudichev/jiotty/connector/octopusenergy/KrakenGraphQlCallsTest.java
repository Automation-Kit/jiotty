package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;

import static com.google.common.base.Preconditions.checkNotNull;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenJwts.createJwt;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class KrakenGraphQlCallsTest {
    private static final String OPERATION_NAME = OctopusEnergyImpl.COSTED_CONSUMPTION_OPERATION_NAME;
    private static final String FIRST_READING_PLACE = "data.account.properties[0].measurements.edges[0].node";
    /// A `pageInfo` stating that no other page precedes or follows the page.
    private static final String PAGE_INFO_OF_READINGS_DATA =
            "{\"hasNextPage\": false, \"endCursor\": \"end\", \"hasPreviousPage\": false, \"startCursor\": \"start\"}";

    @Test
    void readReadingsPage_answerWithNeitherErrorsNorData_fails() {
        assertThatThrownBy(() -> KrakenGraphQlCalls.readReadingsPage(OPERATION_NAME, "{\"data\": null}", _ -> {}))
                .isExactlyInstanceOf(RuntimeException.class)
                .hasMessage("Octopus answered " + OPERATION_NAME + " with no data");
    }

    /// An answer that lists errors fails with the first non-blank `extensions.errorCode` among the listed errors, or with
    /// [KrakenGraphQlException#NO_ERROR_CODE] when no listed error has a non-blank `extensions.errorCode`.
    @ParameterizedTest
    @MethodSource
    void readReadingsPage_errors_failWithTheFirstErrorCode(String answer, String expectedErrorCode) {
        assertThatThrownBy(() -> KrakenGraphQlCalls.readReadingsPage(OPERATION_NAME, answer, _ -> {}))
                .isInstanceOfSatisfying(KrakenGraphQlException.class, exception -> assertThat(exception.errorCode()).isEqualTo(expectedErrorCode));
    }

    static Stream<Arguments> readReadingsPage_errors_failWithTheFirstErrorCode() {
        return Stream.of(arguments("""
                                   {"data": {"account": {}}, "errors": [{"message": "failed"}]}
                                   """, KrakenGraphQlException.NO_ERROR_CODE),
                         arguments("""
                                   {"errors": [{"message": "first", "extensions": {"errorCode": " "}},
                                               {"message": "second", "extensions": {"errorCode": "KT-CT-4321"}}]}
                                   """, "KT-CT-4321"));
    }

    @Test
    void readReadingsPage_emptyErrors_readTheData() {
        KrakenGraphQlCalls.ReadingsPageCursors cursors = KrakenGraphQlCalls.readReadingsPage(OPERATION_NAME, """
                                                                                                             {"data": {"account": {"properties": []}},
                                                                                                              "errors": []}
                                                                                                             """, _ -> {});

        assertThat(cursors.nextPageCursor()).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html>bad request</html>", "{\"detail\": \"bad request\"}", "{\"errors\": []}", "null", "[1]"})
    void errorCodeExtractor_bodyWithoutGraphQlErrors_extractsNothing(String body) {
        assertThat(KrakenGraphQlCalls.ERROR_CODE_EXTRACTOR.extract(BAD_REQUEST_400, body)).isEmpty();
    }

    @Test
    void errorCodeExtractor_graphQlErrors_extractTheCodeAlone() {
        String body = """
                      {"errors": [{"message": "Unable to read account A-12345678", "extensions": {"errorCode": "KT-CT-4321"}}]}
                      """;

        assertThat(KrakenGraphQlCalls.ERROR_CODE_EXTRACTOR.extract(BAD_REQUEST_400, body)).hasValue("KT-CT-4321");
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html>bad gateway 3.083</html>", "null"})
    void readReadingsPage_bodyThatIsNoAnswer_failsWithoutQuotingIt(String body) {
        assertThatThrownBy(() -> KrakenGraphQlCalls.readReadingsPage(OPERATION_NAME, body, _ -> {}))
                .hasMessageStartingWith("Octopus' GraphQL answer")
                .hasMessageNotContaining("3.083")
                .hasNoCause();
    }

    /// A body that is empty or is not a JSON object names no place in the answer, so the message ends after what failed.
    @ParameterizedTest
    @ValueSource(strings = {"", "[3.083]"})
    void readReadingsPage_bodyThatIsEmptyOrNotAJsonObject_failsNamingNoPlace(String body) {
        assertThatThrownBy(() -> KrakenGraphQlCalls.readReadingsPage(OPERATION_NAME, body, _ -> {}))
                .hasMessage("Octopus' GraphQL answer cannot be read")
                .hasNoCause();
    }

    @Test
    void readToken_renewsTheMarginBeforeTheExpiry_andLeavesTheTokenOutOfItsString() {
        Instant expiry = Instant.parse("2026-12-03T14:00:00Z");
        String jwt = createJwt("{\"exp\":" + expiry.getEpochSecond() + ",\"sub\":\"kraken\"}");

        KrakenGraphQlCalls.KrakenToken token = readToken(createTokenData(jwt));

        assertThat(token.value()).isEqualTo(jwt);
        assertThat(token.renewalTime()).isEqualTo(expiry.minus(KrakenGraphQlCalls.TOKEN_RENEWAL_MARGIN));
        assertThat(token.toString()).doesNotContain(jwt);
    }

    @ParameterizedTest
    @ValueSource(strings = {"opaque-token", "header-only.", "header.payload"})
    void readToken_tokenThatIsNotAJwt_fails(String token) {
        assertThatThrownBy(() -> readToken(createTokenData(token))).hasMessage("Octopus' Kraken token is not a JWT");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"sub\":\"kraken\"}", "null"})
    void readToken_jwtWithoutAnExpiry_fails(String payload) {
        assertThatThrownBy(() -> readToken(createTokenData(createJwt(payload))))
                .hasMessage("Octopus' Kraken token states no expiry")
                .hasNoCause();
    }

    /// The payload of a JWT identifies the account, so the failure quotes none of it.
    @ParameterizedTest
    @MethodSource
    void readToken_jwtWithAPayloadThatCannotBeRead_failsWithoutQuotingIt(String token) {
        assertThatThrownBy(() -> readToken(createTokenData(token)))
                .hasMessage("Octopus' Kraken token has a payload that cannot be read")
                .hasNoCause();
    }

    static Stream<String> readToken_jwtWithAPayloadThatCannotBeRead_failsWithoutQuotingIt() {
        return Stream.of(createJwt("{\"exp\":\"soon\"}"), createJwt("not JSON"), "header.pay!load.signature");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
                                            {"obtainKrakenToken": null}            | obtainKrakenToken
                                            {"obtainKrakenToken": {"token": null}} | token
                                            """)
    void readToken_answerWithoutAToken_failsNamingTheField(String data, String missingFieldName) {
        assertThatThrownBy(() -> readToken(data)).hasMessage("Octopus' GraphQL answer has no " + missingFieldName);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
                                            {"account": null}                                   | account
                                            {"account": {"properties": null}}                   | properties
                                            {"account": {"properties": [{}]}}                   | measurements
                                            {"account": {"properties": [{"measurements": {}}]}} | edges
                                            """)
    void readReadingsPage_answerWithoutAFieldOfThePage_failsNamingTheField(String data, String missingFieldName) {
        assertThatThrownBy(() -> readReadingsPage(data)).hasMessage("Octopus' GraphQL answer has no " + missingFieldName);
    }

    @Test
    void readReadingsPage_readsEachPricedConsumptionLine_byWhatItsLabelNames() {
        String data = createReadingsData("""
                                         {"type": "CONSUMPTION_COST", "label": "Home Low Rate", "value": "0.493",
                                          "costInclTax": {"pricePerUnit": {"amount": "9.9"}}},
                                         {"type": "CONSUMPTION_COST", "label": "EV Standard Rate", "value": "0.61667",
                                          "costInclTax": {"pricePerUnit": {"amount": "34.4638"}}},
                                         {"type": "CONSUMPTION_COST", "label": "Battery Rate", "value": null,
                                          "costInclTax": {"pricePerUnit": {"amount": "9.9"}}},
                                         {"type": "CONSUMPTION_COST", "value": "0.1", "costInclTax": {"pricePerUnit": {"amount": "24.5"}}},
                                         {"type": "CONSUMPTION_COST", "label": "Home Standard Rate", "costInclTax": {"pricePerUnit": {"amount": "24.5"}}},
                                         {"type": "CONSUMPTION_COST", "label": "CONSUMPTION", "value": "0.2", "costInclTax": {"pricePerUnit": null}},
                                         {"type": "CONSUMPTION_COST", "label": "Home Low Rate", "value": "0.3",
                                          "costInclTax": {"pricePerUnit": {"amount": null}}},
                                         {"type": "CONSUMPTION_COST", "label": "Home Low Rate", "value": "0.3", "costInclTax": {"pricePerUnit": {}}},
                                         {"type": "CONSUMPTION_COST", "label": "Home Low Rate", "value": "0.3", "costInclTax": null},
                                         {"type": "STANDING_CHARGE_COST", "label": "STANDING_CHARGE_STANDARD_A", "value": null,
                                          "costInclTax": {"pricePerUnit": {"amount": "1.08"}}}
                                         """);

        assertThat(readReadingsPage(data).readings())
                .singleElement()
                .satisfies(reading -> {
                    assertThat(reading.start()).isEqualTo(Instant.parse("2026-12-03T22:00:00Z"));
                    assertThat(reading.end()).isEqualTo(Instant.parse("2026-12-03T22:30:00Z"));
                    assertThat(reading.kWh()).isEqualTo(3.083);
                    assertThat(reading.lines()).containsExactly(
                            CostLine.builder().setConsumer(CostLineConsumer.HOME).setLabel("Home Low Rate").setKWh(0.493).setUnitPricePence(9.9).build(),
                            CostLine.builder()
                                    .setConsumer(CostLineConsumer.EV)
                                    .setLabel("EV Standard Rate")
                                    .setKWh(0.61667)
                                    .setUnitPricePence(34.4638)
                                    .build(),
                            CostLine.builder().setConsumer(CostLineConsumer.UNRECOGNISED).setLabel("Battery Rate").setKWh(0).setUnitPricePence(9.9).build(),
                            CostLine.builder().setConsumer(CostLineConsumer.UNRECOGNISED).setLabel("").setKWh(0.1).setUnitPricePence(24.5).build(),
                            CostLine.builder().setConsumer(CostLineConsumer.HOME).setLabel("Home Standard Rate").setKWh(0).setUnitPricePence(24.5).build());
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"metaData\": {\"statistics\": []}", "\"metaData\": {\"statistics\": null}", "\"metaData\": null"})
    void readReadingsPage_readingWithEmptyOrAbsentStatistics_hasNoLines(String metaData) {
        String data = createReadingsData("").replace("\"metaData\": {\"statistics\": []}", metaData);

        assertThat(readReadingsPage(data).readings())
                .singleElement()
                .satisfies(reading -> assertThat(reading.lines()).isEmpty());
    }

    @Test
    void readReadingsPage_numbersSentAsJsonNumbers_areRead() {
        String data = createReadingsData("""
                                         {"type": "CONSUMPTION_COST", "label": "EV Low Rate", "value": 0.5, "costInclTax": {"pricePerUnit": {"amount": 7.5}}}
                                         """).replace("\"3.083\"", "3.083");

        assertThat(readReadingsPage(data).readings())
                .singleElement()
                .satisfies(reading -> {
                    assertThat(reading.kWh()).isEqualTo(3.083);
                    assertThat(reading.lines()).containsExactly(
                            CostLine.builder().setConsumer(CostLineConsumer.EV).setLabel("EV Low Rate").setKWh(0.5).setUnitPricePence(7.5).build());
                });
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"account\": {\"properties\": []}}",
            "{\"account\": {\"properties\": [{\"measurements\": {\"pageInfo\": {\"hasNextPage\": false, \"hasPreviousPage\": false}, \"edges\": []}}]}}",
            "{\"account\": {\"properties\": [{\"measurements\": {\"pageInfo\": null, \"edges\": []}}]}}"})
    void readReadingsPage_answerThatListsNoReadings_isAnEmptyPage(String data) {
        Page page = readReadingsPage(data);

        assertThat(page.readings()).isEmpty();
        assertThat(page.cursors().nextPageCursor()).isEmpty();
        assertThat(page.cursors().previousPageCursor()).isEmpty();
    }

    @ParameterizedTest
    @MethodSource
    void readReadingsPage_takesTheCursorsOfThePropertyWithOtherPages(String data,
                                                                     Optional<String> expectedNextPageCursor,
                                                                     Optional<String> expectedPreviousPageCursor) {
        KrakenGraphQlCalls.ReadingsPageCursors cursors = readReadingsPage(data).cursors();

        assertThat(cursors.nextPageCursor()).isEqualTo(expectedNextPageCursor);
        assertThat(cursors.previousPageCursor()).isEqualTo(expectedPreviousPageCursor);
    }

    static Stream<Arguments> readReadingsPage_takesTheCursorsOfThePropertyWithOtherPages() {
        return Stream.of(arguments("""
                                   {"account": {"properties": [
                                       {"measurements": {"pageInfo": {"hasNextPage": false, "endCursor": "other-end", "hasPreviousPage": false,
                                                                      "startCursor": null},
                                                         "edges": []}},
                                       {"measurements": {"pageInfo": {"hasNextPage": true, "endCursor": "end", "hasPreviousPage": true,
                                                                      "startCursor": "start"},
                                                         "edges": []}}]}}
                                   """, Optional.of("end"), Optional.of("start")),
                         arguments("""
                                   {"account": {"properties": [
                                       {"measurements": {"pageInfo": {"hasNextPage": false, "endCursor": "end", "hasPreviousPage": true,
                                                                      "startCursor": "start"},
                                                         "edges": []}}]}}
                                   """, Optional.empty(), Optional.of("start")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
                                            null                                                                 | pageInfo
                                            {"hasNextPage": true, "endCursor": null, "hasPreviousPage": false}   | endCursor
                                            {"hasNextPage": false, "hasPreviousPage": true, "startCursor": null} | startCursor
                                            """)
    void readReadingsPage_pageWithReadingsWithoutAFieldOfItsCursors_failsNamingTheField(String pageInfo, String missingFieldName) {
        String data = createReadingsData("").replace(PAGE_INFO_OF_READINGS_DATA, pageInfo);

        assertThatThrownBy(() -> readReadingsPage(data)).hasMessage("Octopus' GraphQL answer has no " + missingFieldName);
    }

    @Test
    void readReadingsPage_lastPage_hasNoNextPageCursor() {
        assertThat(readReadingsPage(createReadingsData("")).cursors().nextPageCursor()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
                                            "3.083"                   | "3.08x"        | value
                                            "3.083"                   | true           | value
                                            "3.083"                   | {"kWh": 3.083} | value
                                            2026-12-03T22:00:00+00:00 | 3 Dec 22:00    | startAt
                                            """)
    void readReadingsPage_readingWithAValueThatCannotBeRead_failsNamingThePlaceWithoutQuotingTheValue(String readableValue,
                                                                                                      String unreadableValue,
                                                                                                      String fieldName) {
        String answer = createAnswer(createReadingsData("").replace(readableValue, unreadableValue));

        assertThatThrownBy(() -> KrakenGraphQlCalls.readReadingsPage(OPERATION_NAME, answer, _ -> {}))
                .hasMessage("Octopus' GraphQL answer cannot be read at " + FIRST_READING_PLACE + '.' + fieldName)
                .hasNoCause();
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"value\": null", "\"unit\": \"kWh\""})
    void readReadingsPage_readingWithANullOrAbsentNumber_failsNamingTheField(String value) {
        String data = createReadingsData("").replace("\"value\": \"3.083\"", value);

        assertThatThrownBy(() -> readReadingsPage(data)).hasMessage("Octopus' GraphQL answer has no value");
    }

    /// The query selects the type and the smart-control status of each device and no field that identifies a device. GDPR.md's entry for the devices read
    /// names this test.
    @Test
    void devicesQuery_selectsOnlyTheTypeAndTheStatusOfEachDevice() {
        assertThat(KrakenGraphQlCalls.DEVICES_QUERY)
                .isEqualTo("query($accountNumber:String!){devices(accountNumber:$accountNumber){deviceType status{isSuspended currentState}}}");
    }

    @Test
    void readDevices_readsEachDevice_inTheAnswersOrder_withAStateMissingFromOctopusSchema() {
        List<SmartFlexDeviceStatus> devices = readDevices("""
                                                          {"devices": [
                                                            {"deviceType": "ELECTRIC_VEHICLES", "id": "00000000-0001",
                                                             "status": {"isSuspended": true, "currentState": "SMART_CONTROL_OFF"}},
                                                            {"deviceType": "HEAT_PUMPS", "status": {"isSuspended": false, "currentState": "NEW_STATE"}}]}
                                                          """);

        assertThat(devices).containsExactly(SmartFlexDeviceStatus.builder()
                                                                 .setDeviceType("ELECTRIC_VEHICLES")
                                                                 .setSuspended(true)
                                                                 .setCurrentState("SMART_CONTROL_OFF")
                                                                 .build(),
                                            SmartFlexDeviceStatus.builder()
                                                                 .setDeviceType("HEAT_PUMPS")
                                                                 .setSuspended(false)
                                                                 .setCurrentState("NEW_STATE")
                                                                 .build());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"isSuspended\": null, \"currentState\": null}", "{}"})
    void readDevices_statusWithANullOrAbsentField_readsItAsEmpty(String status) {
        List<SmartFlexDeviceStatus> devices = readDevices("{\"devices\": [{\"deviceType\": \"ELECTRIC_VEHICLES\", \"status\": " + status + "}]}");

        assertThat(devices).singleElement().satisfies(device -> {
            assertThat(device.isSuspended()).isEmpty();
            assertThat(device.currentState()).isEmpty();
        });
    }

    @Test
    void readDevices_noDevices_isEmpty() {
        assertThat(readDevices("{\"devices\": []}")).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
                                            {"devices": null}                                  | devices
                                            {"devices": [{"status": {}}]}                      | deviceType
                                            {"devices": [{"deviceType": "ELECTRIC_VEHICLES"}]} | status
                                            """)
    void readDevices_answerWithoutAFieldOfADevice_failsNamingTheField(String data, String missingFieldName) {
        assertThatThrownBy(() -> readDevices(data)).hasMessage("Octopus' GraphQL answer has no " + missingFieldName);
    }

    @Test
    void readDevices_errors_failWithTheErrorCode() {
        assertThatThrownBy(() -> KrakenGraphQlCalls.readDevices(OPERATION_NAME, """
                                                                                {"errors": [{"extensions": {"errorCode": "KT-CT-4321"}}]}
                                                                                """))
                .isInstanceOfSatisfying(KrakenGraphQlException.class, exception -> assertThat(exception.errorCode()).isEqualTo("KT-CT-4321"));
    }

    private static List<SmartFlexDeviceStatus> readDevices(String data) {
        return KrakenGraphQlCalls.readDevices(OPERATION_NAME, createAnswer(data));
    }

    private static KrakenGraphQlCalls.KrakenToken readToken(String data) {
        return KrakenGraphQlCalls.readToken(OPERATION_NAME, createAnswer(data));
    }

    private static Page readReadingsPage(String data) {
        List<CostedReading> readings = new ArrayList<>();
        KrakenGraphQlCalls.ReadingsPageCursors cursors = KrakenGraphQlCalls.readReadingsPage(OPERATION_NAME, createAnswer(data), readings::add);
        return new Page(readings, cursors);
    }

    private static String createAnswer(String data) {
        return "{\"data\": " + data + '}';
    }

    /// @return the `data` of a readings answer that lists one reading, of 3.083 kWh from 22:00 on 3 Dec 2026, with `statistics` as its statistics, on a page
    ///         whose `pageInfo` is [#PAGE_INFO_OF_READINGS_DATA]
    private static String createReadingsData(String statistics) {
        return """
               {"account": {"properties": [{"measurements": {
                   "pageInfo": %s,
                   "edges": [{"node": {"value": "3.083", "startAt": "2026-12-03T22:00:00+00:00", "endAt": "2026-12-03T22:30:00+00:00",
                                       "metaData": {"statistics": [%s]}}}]}}]}}
               """.formatted(PAGE_INFO_OF_READINGS_DATA, statistics);
    }

    private static String createTokenData(String token) {
        return "{\"obtainKrakenToken\": {\"token\": \"" + token + "\"}}";
    }

    /// A page of readings that [KrakenGraphQlCalls#readReadingsPage] read.
    ///
    /// @param readings the readings that [KrakenGraphQlCalls#readReadingsPage] passed to its `readingSink`, in that order
    /// @param cursors  the cursors that [KrakenGraphQlCalls#readReadingsPage] returned
    private record Page(List<CostedReading> readings, KrakenGraphQlCalls.ReadingsPageCursors cursors) {
        private Page {
            checkNotNull(readings);
            checkNotNull(cursors);
        }
    }
}
