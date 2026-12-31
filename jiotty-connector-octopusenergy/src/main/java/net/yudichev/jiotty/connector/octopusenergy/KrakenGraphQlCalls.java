package net.yudichev.jiotty.connector.octopusenergy;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.BaseEncoding;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.lang.StringFormattable;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.UnsuccessfulResponseDetailExtractor;
import okhttp3.MediaType;
import okhttp3.RequestBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.function.Consumer;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.Objects.requireNonNullElse;
import static net.yudichev.jiotty.common.lang.EvenMoreObjects.mapIfNotNull;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static net.yudichev.jiotty.common.lang.MoreThrowables.withoutCause;
import static net.yudichev.jiotty.common.rest.HttpStatuses.BAD_REQUEST_400;
import static net.yudichev.jiotty.common.rest.RestClients.WITHHELD_BODY;

/// A utility for building requests to Octopus' Kraken GraphQL API and reading their answers. Every personal value of a request, such as the account number
/// or an MPAN, is passed in the request's variables. The query text of every request is a constant of this class.
final class KrakenGraphQlCalls {
    private static final Logger logger = LogManager.getLogger(KrakenGraphQlCalls.class);

    public static final String GRAPHQL_URL = OctopusEnergyImpl.BASE_URL + "/graphql/";
    /// The GraphQL field that [#OBTAIN_TOKEN_MUTATION] selects, under which the answer's `data` holds the token.
    public static final String TOKEN_FIELD = "obtainKrakenToken";
    /// The GraphQL field that [#READINGS_QUERY] and [#LATEST_READINGS_QUERY] select, under which each property of the answer's `data` holds its readings.
    public static final String READINGS_FIELD = "measurements";
    public static final String API_KEY_VARIABLE = "apiKey";
    public static final String ACCOUNT_NUMBER_VARIABLE = "accountNumber";
    public static final String MPAN_VARIABLE = "mpan";
    public static final String START_AT_VARIABLE = "startAt";
    public static final String END_AT_VARIABLE = "endAt";
    public static final String AFTER_VARIABLE = "after";
    public static final String BEFORE_VARIABLE = "before";
    public static final String OBTAIN_TOKEN_MUTATION =
            "mutation($" + API_KEY_VARIABLE + ":String!){" + TOKEN_FIELD + "(input:{APIKey:$" + API_KEY_VARIABLE + "}){token}}";
    public static final StringFormattable TOKEN_LOGGABLE_URL = createLoggableUrl(TOKEN_FIELD);
    public static final StringFormattable READINGS_LOGGABLE_URL = createLoggableUrl(READINGS_FIELD);
    /// The time between a token's [KrakenToken#renewalTime()] and the expiry of the token.
    public static final Duration TOKEN_RENEWAL_MARGIN = Duration.ofMinutes(5);
    private static final ObjectReader ERRORS_READER = createReader(GraphQlErrors.class);
    /// Extracts, from the body of an unsuccessful response, the first `extensions.errorCode` among the GraphQL errors that the body lists, or
    /// {@value KrakenGraphQlException#NO_ERROR_CODE} when the listed errors carry no `extensions.errorCode`. Extracts nothing from a body that lists no
    /// GraphQL errors.
    public static final UnsuccessfulResponseDetailExtractor ERROR_CODE_EXTRACTOR = (_, body) -> Optional.ofNullable(errorCodeOf(readErrors(body)));
    private static final int READINGS_PAGE_SIZE = 500;
    /// Reads a page of the half-hourly readings of one meter point in time order. The page holds the readings that start in a time range and follow a
    /// cursor. A request without a cursor reads the first page. The request's variables give the meter point, the range and the cursor. The range includes
    /// its start and excludes its end. A page's `endCursor` names the page after it.
    public static final String READINGS_QUERY = createReadingsQuery("first", AFTER_VARIABLE);
    /// Reads a page of the latest half-hourly readings of one meter point in time order. The page holds the readings that start in a time range and precede
    /// a cursor. A request without a cursor reads the latest page. The request's variables give the meter point, the range and the cursor. The range
    /// includes its start and excludes its end. A page's `startCursor` names the page before it.
    public static final String LATEST_READINGS_QUERY = createReadingsQuery("last", BEFORE_VARIABLE);
    /// The GraphQL field that [#DEVICES_QUERY] selects, under which the answer's `data` lists the devices.
    public static final String DEVICES_FIELD = "devices";
    /// Reads the type and the smart-control status of every device that Octopus control on an account. The request's variables give the account. The query
    /// selects no field that identifies a device, such as the device's id, name, make or model.
    public static final String DEVICES_QUERY = "query($" + ACCOUNT_NUMBER_VARIABLE + ":String!){" + DEVICES_FIELD + "(accountNumber:$"
                                               + ACCOUNT_NUMBER_VARIABLE + "){deviceType status{isSuspended currentState}}}";
    public static final StringFormattable DEVICES_LOGGABLE_URL = createLoggableUrl(DEVICES_FIELD);
    /// The `type` of a statistic that prices part of a reading's energy.
    private static final String CONSUMPTION_COST_TYPE = "CONSUMPTION_COST";
    private static final MediaType JSON_MEDIA_TYPE = MediaType.get("application/json");
    private static final ObjectWriter REQUEST_WRITER = Json.createWriterFor(GraphQlRequest.class);
    private static final ObjectReader TOKEN_ANSWER_READER = createAnswerReader(TokenData.class);
    private static final ObjectReader READINGS_ANSWER_READER = createAnswerReader(ReadingsData.class);
    private static final ObjectReader DEVICES_ANSWER_READER = createAnswerReader(DevicesData.class);
    private static final ObjectReader JWT_CLAIMS_READER = createReader(JwtClaims.class);
    private static final BaseEncoding JWT_PART_ENCODING = BaseEncoding.base64Url().omitPadding();
    /// The position of a page that no other page of readings precedes or follows.
    private static final PageInfo NO_OTHER_PAGE = new PageInfo(false, null, false, null);

    private KrakenGraphQlCalls() {
    }

    /// @return what log lines and failure messages show for a request of the GraphQL field `fieldName`: the endpoint and the field
    private static StringFormattable createLoggableUrl(String fieldName) {
        String loggableUrl = GRAPHQL_URL + '#' + fieldName;
        return appendable -> Append.to(appendable, loggableUrl);
    }

    /// @param pageSizeArgument the argument of [#READINGS_FIELD] that holds the page size: `first` to page forwards, `last` to page backwards
    /// @param cursorVariable   the variable that holds the cursor of the page to read past, which is also the argument of [#READINGS_FIELD] that takes it
    /// @return a query of one page of the half-hourly readings of one meter point that start in a time range, with the cursors of the pages either side of
    ///         it
    private static String createReadingsQuery(String pageSizeArgument, String cursorVariable) {
        return """
               query($%5$s:String!,$%6$s:String!,$%7$s:DateTime!,$%8$s:DateTime!,$%2$s:String){\
               account(accountNumber:$%5$s){properties{%3$s(%1$s:%4$d,%2$s:$%2$s,startAt:$%7$s,\
               endAt:$%8$s,utilityFilters:[{electricityFilters:{readingFrequencyType:THIRTY_MIN_INTERVAL,\
               marketSupplyPointId:$%6$s}}]){pageInfo{hasNextPage endCursor hasPreviousPage startCursor}\
               edges{node{value ... on IntervalMeasurementType{startAt endAt metaData{statistics{type label value \
               costInclTax{pricePerUnit{amount}}}}}}}}}}}""".formatted(pageSizeArgument,
                                                                       cursorVariable,
                                                                       READINGS_FIELD,
                                                                       READINGS_PAGE_SIZE,
                                                                       ACCOUNT_NUMBER_VARIABLE,
                                                                       MPAN_VARIABLE,
                                                                       START_AT_VARIABLE,
                                                                       END_AT_VARIABLE);
    }

    /// @return a reader of an answer whose `data` is a `dataType`
    private static ObjectReader createAnswerReader(Class<?> dataType) {
        ObjectReader reader = createReader(GraphQlAnswer.class);
        return reader.forType(reader.getTypeFactory().constructParametricType(GraphQlAnswer.class, dataType));
    }

    /// @return a reader of `type` that skips the fields that `type` does not hold, such as the `message` of an error
    private static ObjectReader createReader(Class<?> type) {
        return Json.createReaderFor(type).without(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    }

    /// Creates the body of a request that runs `query` with the variables in `valuesByVariableName`. The body is written whole into memory, because each
    /// retry of the call sends it again.
    public static RequestBody createRequestBody(String query, ImmutableMap<String, String> valuesByVariableName) {
        return RequestBody.create(getAsUnchecked(() -> REQUEST_WRITER.writeValueAsBytes(new GraphQlRequest(query, valuesByVariableName))),
                                  JSON_MEDIA_TYPE);
    }

    /// @return a [KrakenGraphQlException] whose [KrakenGraphQlException#errorCode()] is the body of the first [HttpResponseException] in the causal chain of
    ///         `failure`, when that [HttpResponseException] has status 400 and a body that an [UnsuccessfulResponseDetailExtractor] extracted; `failure`
    ///         otherwise
    public static Throwable toKrakenGraphQlFailure(String operationName, Throwable failure) {
        HttpResponseException responseException = HttpResponseException.findIn(failure).orElse(null);
        return responseException != null && responseException.statusCode() == BAD_REQUEST_400 && !responseException.body().equals(WITHHELD_BODY)
               ? new KrakenGraphQlException(operationName, responseException.body(), failure)
               : failure;
    }

    /// Reads the token from `body`, the answer to {@value #OBTAIN_TOKEN_MUTATION}.
    ///
    /// @param operationName names the request in the failures that this method throws
    /// @throws KrakenGraphQlException when the answer lists errors
    /// @throws RuntimeException       when `body` cannot be read, or the answer holds no token that states its expiry
    public static KrakenToken readToken(String operationName, String body) {
        TokenData data = readData(operationName, readAnswer(TOKEN_ANSWER_READER, body));
        return createToken(requireField(requireField(data.result(), TOKEN_FIELD).token(), "token"));
    }

    /// Reads the page of readings from `body`, the answer to [#READINGS_QUERY] or [#LATEST_READINGS_QUERY], and passes each reading of the page to
    /// `readingSink` in time order. The query filters the readings of every property of the account by one meter point. Only the property that holds the
    /// meter point lists readings, and the cursors are that property's.
    ///
    /// @param operationName names the request in the failures that this method throws
    /// @return the cursors of the pages either side of the page
    /// @throws KrakenGraphQlException when the answer lists errors
    /// @throws RuntimeException       when `body` cannot be read, or the answer lacks a field that a page needs
    public static ReadingsPageCursors readReadingsPage(String operationName, String body, Consumer<? super CostedReading> readingSink) {
        ReadingsData data = readData(operationName, readAnswer(READINGS_ANSWER_READER, body));
        List<Property> properties = requireField(requireField(data.account(), "account").properties(), "properties");
        PageInfo cursors = NO_OTHER_PAGE;
        for (Property property : properties) {
            Connection connection = requireField(property.readings(), READINGS_FIELD);
            List<Edge> edges = requireField(connection.edges(), "edges");
            PageInfo pageInfo = connection.pageInfo();
            if (!edges.isEmpty() || pageInfo != null && (pageInfo.hasNextPage() || pageInfo.hasPreviousPage())) {
                cursors = requireField(pageInfo, "pageInfo");
            }
            for (Edge edge : edges) {
                readingSink.accept(readReading(requireField(edge.node(), "node")));
            }
        }
        return new ReadingsPageCursors(cursors.hasNextPage() ? Optional.of(requireField(cursors.endCursor(), "endCursor")) : Optional.empty(),
                                       cursors.hasPreviousPage() ? Optional.of(requireField(cursors.startCursor(), "startCursor")) : Optional.empty());
    }

    /// Reads the devices from `body`, the answer to [#DEVICES_QUERY].
    ///
    /// @param operationName names the request in the failures that this method throws
    /// @return the status of each device, in the answer's order
    /// @throws KrakenGraphQlException when the answer lists errors
    /// @throws RuntimeException       when `body` cannot be read, or the answer lacks a device's type or status
    public static List<SmartFlexDeviceStatus> readDevices(String operationName, String body) {
        DevicesData data = readData(operationName, readAnswer(DEVICES_ANSWER_READER, body));
        List<Device> devices = requireField(data.devices(), DEVICES_FIELD);
        var statuses = ImmutableList.<SmartFlexDeviceStatus>builderWithExpectedSize(devices.size());
        for (Device device : devices) {
            DeviceStatus status = requireField(device.status(), "status");
            statuses.add(SmartFlexDeviceStatus.builder()
                                              .setDeviceType(requireField(device.deviceType(), "deviceType"))
                                              .setSuspended(status.isSuspended())
                                              .setCurrentState(status.currentState())
                                              .build());
        }
        return statuses.build();
    }

    private static <D> GraphQlAnswer<D> readAnswer(ObjectReader answerReader, String body) {
        try {
            return requireField(answerReader.<GraphQlAnswer<D>>readValue(body), "answer");
        } catch (JsonProcessingException e) {
            // The message of `e` can quote a value of the body.
            throw withoutCause(e, "Octopus' GraphQL answer cannot be read" + describePlace(e));
        }
    }

    /// Reads the `data` of `answer`, the answer to the request that `operationName` names.
    ///
    /// @param <D> the type of the answer's `data`
    /// @throws KrakenGraphQlException when `answer` lists errors
    /// @throws RuntimeException       when `answer` holds neither errors nor data
    private static <D> D readData(String operationName, GraphQlAnswer<D> answer) {
        String errorCode = errorCodeOf(answer.errors());
        if (errorCode != null) {
            throw new KrakenGraphQlException(operationName, errorCode);
        }
        D data = answer.data();
        if (data == null) {
            throw new RuntimeException("Octopus answered " + operationName + " with no data");
        }
        return data;
    }

    /// @return the errors that `body` lists; `null` when `body` is not JSON, or lists no errors
    private static @Nullable List<GraphQlError> readErrors(String body) {
        try {
            return mapIfNotNull(ERRORS_READER.readValue(body), GraphQlErrors::errors);
        } catch (JsonProcessingException e) {
            // The message of `e` can quote the body, which can quote a personal value of the request, so the log line names the type of `e` and its place.
            if (logger.isDebugEnabled()) {
                logger.debug("An unsuccessful response's body lists no GraphQL errors that can be read{}: {}", describePlace(e), e.getClass().getSimpleName());
            }
            return null;
        }
    }

    /// @param errors the errors that an answer lists; `null` when the answer lists none or is not JSON
    /// @return the first `extensions.errorCode` among `errors`, or {@value KrakenGraphQlException#NO_ERROR_CODE} when no element of `errors` holds an
    ///         `extensions.errorCode`; `null` when `errors` is `null` or empty
    private static @Nullable String errorCodeOf(@Nullable List<GraphQlError> errors) {
        if (errors == null || errors.isEmpty()) {
            return null;
        }
        for (GraphQlError error : errors) {
            String errorCode = mapIfNotNull(error.extensions(), ErrorExtensions::errorCode);
            if (errorCode != null && !errorCode.isBlank()) {
                return errorCode;
            }
        }
        return KrakenGraphQlException.NO_ERROR_CODE;
    }

    /// @return ` at ` followed by the place in a body at which `failure` stopped reading it, such as ` at data.account.properties[0]`; empty when `failure`
    ///         names no place, as for a body that is empty or is not a JSON object
    private static String describePlace(JsonProcessingException failure) {
        if (failure instanceof JsonMappingException mappingException) {
            List<JsonMappingException.Reference> path = mappingException.getPath();
            if (!path.isEmpty()) {
                return " at " + describePath(path);
            }
        }
        return "";
    }

    /// @return the place in a body that `path` names, such as `data.account.properties[0]`
    private static String describePath(List<JsonMappingException.Reference> path) {
        var description = new StringBuilder(16 * path.size());
        for (JsonMappingException.Reference reference : path) {
            String fieldName = reference.getFieldName();
            if (fieldName != null) {
                if (!description.isEmpty()) {
                    description.append('.');
                }
                description.append(fieldName);
            } else {
                description.append('[').append(reference.getIndex()).append(']');
            }
        }
        return description.toString();
    }

    /// @return a token whose [KrakenToken#renewalTime()] is [#TOKEN_RENEWAL_MARGIN] before the expiry that the `exp` claim of the JWT `jwt` states
    private static KrakenToken createToken(String jwt) {
        int payloadStart = jwt.indexOf('.') + 1;
        int payloadEnd = jwt.indexOf('.', payloadStart);
        if (payloadStart == 0 || payloadEnd < 0) {
            throw new RuntimeException("Octopus' Kraken token is not a JWT");
        }
        JwtClaims claims;
        try {
            claims = JWT_CLAIMS_READER.readValue(JWT_PART_ENCODING.decode(jwt.substring(payloadStart, payloadEnd)));
        } catch (IOException | IllegalArgumentException e) {
            // The message of `e` can quote a value of the payload.
            throw withoutCause(e, "Octopus' Kraken token has a payload that cannot be read");
        }
        Long expiry = mapIfNotNull(claims, JwtClaims::exp);
        if (expiry == null) {
            throw new RuntimeException("Octopus' Kraken token states no expiry");
        }
        return new KrakenToken(jwt, Instant.ofEpochSecond(expiry).minus(TOKEN_RENEWAL_MARGIN));
    }

    private static CostedReading readReading(Reading reading) {
        List<Statistic> statistics = mapIfNotNull(reading.metaData(), MetaData::statistics);
        return CostedReading.builder()
                            .setStart(requireField(reading.startAt(), "startAt"))
                            .setEnd(requireField(reading.endAt(), "endAt"))
                            .setKWh(requireField(reading.value(), "value"))
                            .setLines(statistics == null ? ImmutableList.of() : readCostLines(statistics))
                            .build();
    }

    private static ImmutableList<CostLine> readCostLines(List<Statistic> statistics) {
        var lines = ImmutableList.<CostLine>builderWithExpectedSize(statistics.size());
        for (Statistic statistic : statistics) {
            UnitPrice unitPrice = mapIfNotNull(statistic.costInclTax(), Cost::pricePerUnit);
            if (unitPrice != null && unitPrice.amount().isPresent() && CONSUMPTION_COST_TYPE.equals(statistic.type())) {
                String label = requireNonNullElse(statistic.label(), "");
                lines.add(CostLine.builder()
                                  .setConsumer(CostLineConsumer.fromLabel(label))
                                  .setLabel(label)
                                  .setKWh(statistic.value().orElse(0))
                                  .setUnitPricePence(unitPrice.amount().getAsDouble())
                                  .build());
            }
        }
        return lines.build();
    }

    /// @param value the value of the field `fieldName`; empty when the answer lacks the field
    /// @throws RuntimeException if `value` is empty
    private static double requireField(OptionalDouble value, String fieldName) {
        if (value.isEmpty()) {
            throw createMissingFieldFailure(fieldName);
        }
        return value.getAsDouble();
    }

    /// @param <V>   the type of the field's value
    /// @param value the value of the field `fieldName`; `null` when the answer lacks the field
    /// @throws RuntimeException if `value` is `null`
    private static <V> V requireField(@Nullable V value, String fieldName) {
        if (value == null) {
            throw createMissingFieldFailure(fieldName);
        }
        return value;
    }

    private static RuntimeException createMissingFieldFailure(String fieldName) {
        return new RuntimeException("Octopus' GraphQL answer has no " + fieldName);
    }

    /// A token that authenticates the requests of one account.
    ///
    /// @param value       the token, encoded as a JWT
    /// @param renewalTime the instant from which a new token must be obtained in this token's place
    public record KrakenToken(String value, Instant renewalTime) {
        public KrakenToken {
            checkNotNull(value);
            checkNotNull(renewalTime);
        }

        /// @return the name of the type. A log line must not contain [#value()]: the token authenticates as the account.
        @Override
        public String toString() {
            return "KrakenToken";
        }
    }

    /// The cursors of the pages either side of a page of the readings of one meter point.
    ///
    /// @param nextPageCursor     names the page of the readings after the page; empty on the last page
    /// @param previousPageCursor names the page of the readings before the page; empty on the first page
    public record ReadingsPageCursors(Optional<String> nextPageCursor, Optional<String> previousPageCursor) {
        public ReadingsPageCursors {
            checkNotNull(nextPageCursor);
            checkNotNull(previousPageCursor);
        }
    }

    /// An answer of the GraphQL API.
    ///
    /// @param <D>    the type of the answer's `data`
    /// @param errors the errors that the answer lists; `null` when the answer has no `errors`
    /// @param data   the data that the answer holds; `null` when the answer has no `data`
    private record GraphQlAnswer<D>(@Nullable List<GraphQlError> errors, @Nullable D data) {
    }

    /// The `data` of an answer to {@value #OBTAIN_TOKEN_MUTATION}.
    ///
    /// @param result the result of the mutation, which holds the token; `null` when the `data` has no {@value #TOKEN_FIELD}
    private record TokenData(@JsonProperty(TOKEN_FIELD) @Nullable TokenResult result) {
    }

    /// The `data` of an answer to [#READINGS_QUERY] or [#LATEST_READINGS_QUERY].
    ///
    /// @param account the account whose readings the answer holds; `null` when the `data` has no `account`
    private record ReadingsData(@Nullable Account account) {
    }

    /// The `data` of an answer to [#DEVICES_QUERY].
    ///
    /// @param devices the devices on the account; `null` when the `data` has no {@value #DEVICES_FIELD}
    private record DevicesData(@Nullable List<Device> devices) {
    }

    /// A device that Octopus control on an account.
    ///
    /// @param deviceType Octopus' type of the device, such as `ELECTRIC_VEHICLES`; `null` when the device has no `deviceType`
    /// @param status     the device's smart-control status; `null` when the device has no `status`
    private record Device(@Nullable String deviceType, @Nullable DeviceStatus status) {
    }

    /// The `status` of a device.
    ///
    /// @param isSuspended  `true` if the account holder has suspended Octopus' smart control of the device; `null` when the status has no `isSuspended`
    /// @param currentState Octopus' state of the device, such as `SMART_CONTROL_OFF`; `null` when the status has no `currentState`
    private record DeviceStatus(@Nullable Boolean isSuspended, @Nullable String currentState) {
    }

    /// The `errors` of an answer. An answer with HTTP status 400 has `errors` and no `data`.
    ///
    /// @param errors the errors that the answer lists; `null` when the answer has no `errors`
    private record GraphQlErrors(@Nullable List<GraphQlError> errors) {
    }

    /// One element of the `errors` of an answer.
    ///
    /// @param extensions the details that Octopus add to the error; `null` when the error has no `extensions`
    private record GraphQlError(@Nullable ErrorExtensions extensions) {
    }

    /// The `extensions` of an element of the `errors` of an answer.
    ///
    /// @param errorCode Octopus' code for the error, such as `KT-CT-1124`; `null` when the `extensions` have no `errorCode`
    private record ErrorExtensions(@Nullable String errorCode) {
    }

    /// The result of {@value #OBTAIN_TOKEN_MUTATION}.
    ///
    /// @param token the token, encoded as a JWT; `null` when the result has no `token`
    private record TokenResult(@Nullable String token) {
    }

    /// The claims of a JWT's payload that state the token's expiry.
    ///
    /// @param exp the expiry, in seconds since the epoch; `null` when the payload has no `exp` claim
    private record JwtClaims(@Nullable Long exp) {
    }

    /// The `account` of the `data` of a readings answer.
    ///
    /// @param properties the properties of the account; `null` when the account has no `properties`
    private record Account(@Nullable List<Property> properties) {
    }

    /// A property of an account.
    ///
    /// @param readings one page of the readings of the property's meter point; `null` when the property has no {@value #READINGS_FIELD}
    private record Property(@JsonProperty(READINGS_FIELD) @Nullable Connection readings) {
    }

    /// One page of readings.
    ///
    /// @param pageInfo the position of the page among the pages of readings; `null` when the page has no `pageInfo`
    /// @param edges    the readings of the page; `null` when the page has no `edges`
    private record Connection(@Nullable PageInfo pageInfo, @Nullable List<Edge> edges) {
    }

    /// The position of a page among the pages of readings.
    ///
    /// @param hasNextPage     `true` if a page of readings follows this page
    /// @param endCursor       the cursor of the page's last reading; `null` when the page has no `endCursor`
    /// @param hasPreviousPage `true` if a page of readings precedes this page
    /// @param startCursor     the cursor of the page's first reading; `null` when the page has no `startCursor`
    private record PageInfo(boolean hasNextPage, @Nullable String endCursor, boolean hasPreviousPage, @Nullable String startCursor) {
    }

    /// One element of the `edges` of a page of readings.
    ///
    /// @param node the reading; `null` when the element has no `node`
    private record Edge(@Nullable Reading node) {
    }

    /// A half-hourly reading.
    ///
    /// @param value    the kWh used in the half-hour; empty when the reading has no `value`
    /// @param startAt  the start of the half-hour; `null` when the reading has no `startAt`
    /// @param endAt    the end of the half-hour; `null` when the reading has no `endAt`
    /// @param metaData the metadata that holds the statistics of the reading; `null` when the reading has no `metaData`
    private record Reading(OptionalDouble value, @Nullable Instant startAt, @Nullable Instant endAt, @Nullable MetaData metaData) {
        private Reading {
            checkNotNull(value);
        }
    }

    /// The `metaData` of a reading.
    ///
    /// @param statistics the statistics of the reading's half-hour; `null` when the `metaData` have no `statistics`
    private record MetaData(@Nullable List<Statistic> statistics) {
    }

    /// A statistic of a reading's half-hour. A statistic of type {@value #CONSUMPTION_COST_TYPE} is the part of the reading's energy that Octopus priced at one
    /// rate. A statistic of another type, such as `STANDING_CHARGE_COST`, is another charge for the half-hour.
    ///
    /// @param type        the type of the statistic; `null` when the statistic has no `type`
    /// @param label       Octopus' name for the statistic, such as "EV Low Rate"; `null` when the statistic has no `label`
    /// @param value       for a statistic of type {@value #CONSUMPTION_COST_TYPE}, the kWh that Octopus priced; empty when the statistic has no `value`
    /// @param costInclTax the cost including VAT; `null` when the statistic has no `costInclTax`
    private record Statistic(@Nullable String type, @Nullable String label, OptionalDouble value, @Nullable Cost costInclTax) {
        private Statistic {
            checkNotNull(value);
        }
    }

    /// The `costInclTax` of a statistic.
    ///
    /// @param pricePerUnit the price per kWh including VAT; `null` when the cost has no `pricePerUnit`
    private record Cost(@Nullable UnitPrice pricePerUnit) {
    }

    /// The `pricePerUnit` of a cost.
    ///
    /// @param amount the price per kWh, in pence; empty when the price has no `amount`
    private record UnitPrice(OptionalDouble amount) {
        private UnitPrice {
            checkNotNull(amount);
        }
    }

    private record GraphQlRequest(String query, @JsonProperty("variables") Map<String, String> valuesByVariableName) {
        private GraphQlRequest {
            checkNotNull(query);
            checkNotNull(valuesByVariableName);
        }
    }
}
