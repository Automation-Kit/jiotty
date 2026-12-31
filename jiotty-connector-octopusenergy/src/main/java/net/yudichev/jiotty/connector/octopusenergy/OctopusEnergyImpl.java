package net.yudichev.jiotty.connector.octopusenergy;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.reflect.TypeToken;
import com.google.errorprone.annotations.concurrent.GuardedBy;
import com.google.inject.BindingAnnotation;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.inject.Inject;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import net.yudichev.jiotty.common.async.backoff.RetryableOperationExecutor;
import net.yudichev.jiotty.common.inject.BaseLifecycleComponent;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.BaseIdempotentCloseable;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.ConcurrentDeduplicatingConsumer;
import net.yudichev.jiotty.common.lang.MutableReference;
import net.yudichev.jiotty.common.lang.StringFormattable;
import net.yudichev.jiotty.common.misc.UpstreamGoneException;
import net.yudichev.jiotty.common.misc.UpstreamHealthHandler;
import net.yudichev.jiotty.common.misc.UpstreamHealthReporting;
import net.yudichev.jiotty.common.observer.ObservableValue;
import net.yudichev.jiotty.common.rest.HttpClientFactory;
import net.yudichev.jiotty.common.rest.HttpRequestMetricTags;
import net.yudichev.jiotty.common.rest.HttpResponseException;
import net.yudichev.jiotty.common.rest.RestClients;
import net.yudichev.jiotty.common.rest.RoutineHttpStatuses;
import net.yudichev.jiotty.common.security.AuthState;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.KrakenToken;
import net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.ReadingsPageCursors;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static com.google.common.collect.ImmutableList.toImmutableList;
import static com.google.common.io.BaseEncoding.base64;
import static com.google.common.net.HttpHeaders.AUTHORIZATION;
import static java.lang.Math.toIntExact;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.CompletableFuture.failedFuture;
import static net.yudichev.jiotty.common.lang.Closeable.closeSafelyIfNotNull;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessage;
import static net.yudichev.jiotty.common.lang.HumanReadableExceptionMessage.humanReadableMessageFormattable;
import static net.yudichev.jiotty.common.lang.MoreThrowables.findInCausalChain;
import static net.yudichev.jiotty.common.misc.SharedUpstreamOutage.indicatesTransientSharedOutage;
import static net.yudichev.jiotty.common.rest.HttpStatuses.FORBIDDEN_403;
import static net.yudichev.jiotty.common.rest.HttpStatuses.GONE_410;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static net.yudichev.jiotty.common.rest.HttpStatuses.isRedirection;
import static net.yudichev.jiotty.common.rest.RestClients.DEFAULT_CALL_RETRY_COUNT;
import static net.yudichev.jiotty.common.rest.RestClients.call;
import static net.yudichev.jiotty.common.rest.RestClients.callLoggingResponseBody;
import static net.yudichev.jiotty.common.rest.RestClients.forEachPage;
import static net.yudichev.jiotty.common.rest.RestClients.paginate;
import static net.yudichev.jiotty.common.rest.RestClients.shutdown;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.ACCOUNT_NUMBER_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.AFTER_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.API_KEY_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.BEFORE_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.DEVICES_LOGGABLE_URL;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.DEVICES_QUERY;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.END_AT_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.ERROR_CODE_EXTRACTOR;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.GRAPHQL_URL;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.LATEST_READINGS_QUERY;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.MPAN_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.OBTAIN_TOKEN_MUTATION;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.READINGS_LOGGABLE_URL;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.READINGS_QUERY;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.START_AT_VARIABLE;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.TOKEN_LOGGABLE_URL;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.createRequestBody;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.readReadingsPage;
import static net.yudichev.jiotty.connector.octopusenergy.KrakenGraphQlCalls.toKrakenGraphQlFailure;

/// [Guide 1](https://octopus.energy/blog/agile-smart-home-diy/), [Guide 2](https://www.guylipman.com/octopus/api_guide.html)
// WeakerAccess: public outer surface; see java-style "internal APIs on non-public types" rule (applies even though this class is public).
// FieldAccessNotGuarded, NonFinalGuard: @GuardedBy("executor") marks executor confinement, which IntelliJ's lock analysis cannot see.
@SuppressWarnings({"WeakerAccess", "FieldAccessNotGuarded", "NonFinalGuard"})
public class OctopusEnergyImpl extends BaseLifecycleComponent implements OctopusEnergy {
    static final String BASE_URL = "https://api.oegb-kraken.energy/v1";
    /// Page size requested on every ranged half-hourly fetch of consumption or rates. Octopus defaults to 100 rows per page. A year of half-hourly data, about
    /// 17 500 rows, then takes about 176 sequential page requests and minutes. A sweep that long eventually meets a transient gateway 502, which fails the
    /// whole fetch. With the maximum page size, a year of consumption takes a single request of about 1 s. A year of rates takes about 12 pages, because the
    /// rates endpoint caps each page at 1 500 rows. Both the request count and the time in which a 502 can fail the fetch shrink about 100 times.
    /// Pagination follows `next`, so a multi-year range beyond one page is handled normally.
    @VisibleForTesting
    static final int MAX_PAGE_SIZE = 25_000;
    @VisibleForTesting
    static final String STANDARD_UNIT_RATES_PATH = "standard-unit-rates/";
    @VisibleForTesting
    static final String TOKEN_OPERATION_NAME = "obtain Octopus Kraken token";
    @VisibleForTesting
    static final String COSTED_CONSUMPTION_OPERATION_NAME = "get Octopus costed consumption";
    @VisibleForTesting
    static final String LATEST_COSTED_READING_OPERATION_NAME = "get Octopus latest costed reading";
    @VisibleForTesting
    static final String SMART_FLEX_DEVICES_OPERATION_NAME = "get Octopus smart-flex devices";
    @VisibleForTesting
    static final String ACCOUNT_OPERATION_NAME = "get Octopus account";
    @VisibleForTesting
    static final String ADDRESS_CHECK_OPERATION_NAME = "check the Octopus API address";
    @VisibleForTesting
    static final String HTTP_SERVICE = "octopus";
    /// The routine statuses of the requests that [AccountServiceImpl#authedGetCall] builds, which carry one account's API key in the `Authorization` header.
    /// Octopus responds with a 401 or a 403 when it rejects that key.
    private static final RoutineHttpStatuses ACCOUNT_REQUEST_ROUTINE_STATUSES = RoutineHttpStatuses.of(UNAUTHORIZED_401, FORBIDDEN_403);
    private static final OctopusRequestTag DEVICES_TAG = new OctopusRequestTag(OctopusCall.DEVICES, RangeBucket.NONE);
    private static final OctopusRequestTag PRODUCTS_TAG = new OctopusRequestTag(OctopusCall.PRODUCTS, RangeBucket.NONE);
    private static final OctopusRequestTag PRODUCT_DETAILS_TAG = new OctopusRequestTag(OctopusCall.PRODUCT_DETAILS, RangeBucket.NONE);
    private static final OctopusRequestTag ACCOUNT_TAG = new OctopusRequestTag(OctopusCall.ACCOUNT, RangeBucket.NONE);
    private static final OctopusRequestTag KRAKEN_TOKEN_TAG = new OctopusRequestTag(OctopusCall.KRAKEN_TOKEN, RangeBucket.NONE);
    private static final HttpUrl API_URL = HttpUrl.get(BASE_URL);
    /// The product listing, and the prefix of every product's address.
    @VisibleForTesting
    static final String PRODUCTS_URL = BASE_URL + "/products/";
    private static final HttpUrl PRODUCTS_HTTP_URL = HttpUrl.get(PRODUCTS_URL);
    /// When the first [#checkApiAddress()] runs after start-up.
    @VisibleForTesting
    static final Duration ADDRESS_CHECK_INITIAL_DELAY = Duration.ofMinutes(1);
    @VisibleForTesting
    static final Duration ADDRESS_CHECK_PERIOD = Duration.ofDays(1);
    private static final TypeToken<ProductsPage> PRODUCTS_PAGE_TYPE = new TypeToken<>() {};
    private static final TypeToken<ProductDetails> PRODUCT_DETAILS_TYPE = new TypeToken<>() {};
    /// The number of products that [RestClients#paginate] sizes its list for on a `/products/` fetch; a larger number costs only unused capacity.
    private static final int EXPECTED_PRODUCT_COUNT = 265;
    /// Octopus rates / standing charges arrive in half-hour slots, so this is the divisor that converts a `(from, to)` window into a slot count.
    private static final Duration HALF_HOUR = Duration.ofMinutes(30);
    /// Sizing hint for a day or night rate fetch: those rates change with the price cap, a few times a year, so a request returns a handful of rows.
    private static final int DAY_OR_NIGHT_RATE_COUNT_HINT = 4;
    private static final TypeToken<OctopusAccountData> ACCOUNT_TYPE = new TypeToken<>() {};
    private static final TypeToken<ConsumptionPage> CONSUMPTION_PAGE_TYPE = new TypeToken<>() {};
    private static final TypeToken<StandardUnitRates> UNIT_RATES_TYPE = new TypeToken<>() {};
    private static final TypeToken<StandingChargesPage> STANDING_CHARGES_PAGE_TYPE = new TypeToken<>() {};

    private static final Logger logger = LogManager.getLogger(OctopusEnergyImpl.class);

    private final Map<Character, RegionServiceImpl> regionServices = new ConcurrentHashMap<>();
    private final Map<AccountKey, AccountServiceImpl> accountServices = new ConcurrentHashMap<>();
    /// Notified of the Octopus API's health; [#reportingHealth(String, Supplier)] says when.
    private final UpstreamHealthHandler healthHandler;
    /// Retries the transient shared-outage failures of every call, so a transient outage is reported as an upstream failure only once it is sustained.
    private final RetryableOperationExecutor retryableOperationExecutor;
    private final TaskFailureReporter taskFailureReporter;
    private final ExecutorFactory executorFactory;
    private final CurrentDateTimeProvider timeProvider;
    private final OctopusApiMetrics apiMetrics;
    private final HttpClientFactory httpClientFactory;
    /// The names of the operations that failed with an [UpstreamGoneException] and have not succeeded since.
    @GuardedBy("executor")
    private final Set<String> activeGoneOperationNames = new HashSet<>();

    private SchedulingExecutor executor;
    private OkHttpClient client;

    @Inject
    public OctopusEnergyImpl(@Dependency UpstreamHealthHandler healthHandler,
                             @Dependency RetryableOperationExecutor retryableOperationExecutor,
                             TaskFailureReporter taskFailureReporter,
                             ExecutorFactory executorFactory,
                             CurrentDateTimeProvider timeProvider,
                             @Dependency MeterRegistry meterRegistry,
                             HttpClientFactory httpClientFactory) {
        this.healthHandler = checkNotNull(healthHandler);
        this.retryableOperationExecutor = checkNotNull(retryableOperationExecutor);
        this.taskFailureReporter = checkNotNull(taskFailureReporter);
        this.executorFactory = checkNotNull(executorFactory);
        this.timeProvider = checkNotNull(timeProvider);
        this.httpClientFactory = checkNotNull(httpClientFactory);
        apiMetrics = new OctopusApiMetrics(meterRegistry, taskFailureReporter);
    }

    @Override
    protected void doStart() {
        executor = executorFactory.createSingleThreadedSchedulingExecutor("OctopusEnergy");
        client = createHttpClient();
        executor.scheduleAtFixedRate(ADDRESS_CHECK_INITIAL_DELAY, ADDRESS_CHECK_PERIOD, this::checkApiAddress);
    }

    @Override
    protected void doStop() {
        closeSafelyIfNotNull(logger, () -> shutdown(client), executor);
    }

    /// Creates the client that sends every request of this connector. The client follows no redirect, for two reasons:
    ///
    /// - A followed redirect to another host would send the account call without its `Authorization` header. Octopus would then reject the call, and the
    ///   user would be told that a valid API key is wrong.
    /// - A followed 307 or 308 would send the body of a token request, which holds the account's API key, to the redirect's host.
    @VisibleForTesting
    OkHttpClient createHttpClient() {
        return httpClientFactory.newClient(HTTP_SERVICE, builder -> builder.followRedirects(false).followSslRedirects(false));
    }

    /// Reads the product listing and compares each product's `self` link with [#PRODUCTS_URL], then records the [AddressCheckOutcome] in the metrics.
    /// Octopus builds the product links from the address that Octopus serves the API at. After a move of the API, the links name the new address before
    /// any endpoint answers 410.
    ///
    /// The check does not go through [#reportingHealth(String, Supplier)]. That method reports a recovery only once each failed operation has succeeded
    /// since. A failed check would delay that report until a check succeeds, [#ADDRESS_CHECK_PERIOD] later at the earliest.
    private void checkApiAddress() {
        apiMetrics.timeCall(() -> retryableOperationExecutor.withBackOffAndRetry(ADDRESS_CHECK_OPERATION_NAME,
                                                                                 () -> callLoggingResponseBody(openGetCall(PRODUCTS_URL, PRODUCTS_TAG),
                                                                                                               PRODUCTS_PAGE_TYPE,
                                                                                                               DEFAULT_CALL_RETRY_COUNT)),
                            PRODUCTS_TAG)
                  .whenComplete((page, failure) -> executor.tryExecute(
                          "Record the Octopus API address check",
                          () -> ifNotStopped(() -> apiMetrics.recordAddressCheck(failure == null ? listingOutcome(page) : failedAddressOutcome(failure)))));
    }

    /// @return the outcome of the check of `page`:
    /// - [AddressCheckOutcome#MATCHES] when every `self` link of the listing passes [#underProductListing(HttpUrl)];
    /// - [AddressCheckOutcome#DIFFERS] at the first `self` link that fails [#underProductListing(HttpUrl)] or does not parse;
    /// - [AddressCheckOutcome#MISSING] when no product carries a `self` link.
    private static AddressCheckOutcome listingOutcome(ProductsPage page) {
        boolean anySelfLink = false;
        for (Product product : page.results()) {
            for (ProductLink link : product.links()) {
                if ("self".equals(link.rel())) {
                    HttpUrl url = HttpUrl.parse(link.href());
                    if (url == null || !underProductListing(url)) {
                        logger.info("Octopus' product listing links to {}, not under {}; the API may have moved",
                                    url == null ? "an unparseable address" : url,
                                    PRODUCTS_HTTP_URL);
                        return AddressCheckOutcome.DIFFERS;
                    }
                    anySelfLink = true;
                }
            }
        }
        if (!anySelfLink) {
            logger.info("No product in Octopus' listing at {} carries a self link to check the API address against", PRODUCTS_HTTP_URL);
            return AddressCheckOutcome.MISSING;
        }
        logger.debug("Every product in Octopus' listing links under {}", PRODUCTS_HTTP_URL);
        return AddressCheckOutcome.MATCHES;
    }

    /// @return `true` if `url` has the scheme, host and port of [#PRODUCTS_URL] and a path that starts with the path of [#PRODUCTS_URL]
    private static boolean underProductListing(HttpUrl url) {
        return url.scheme().equals(PRODUCTS_HTTP_URL.scheme())
               && url.host().equals(PRODUCTS_HTTP_URL.host())
               && url.port() == PRODUCTS_HTTP_URL.port()
               && url.encodedPath().startsWith(PRODUCTS_HTTP_URL.encodedPath());
    }

    /// Classifies a failed read of the product listing. A failure that is neither an HTTP answer nor an I/O failure can only come from a bug. Such a failure
    /// also goes to the [TaskFailureReporter].
    ///
    /// @return [AddressCheckOutcome#MOVED] on a 410 or a redirection, [AddressCheckOutcome#FAILED] otherwise
    private AddressCheckOutcome failedAddressOutcome(Throwable failure) {
        HttpResponseException response = HttpResponseException.findIn(failure).orElse(null);
        if (response == null) {
            if (findInCausalChain(failure, IOException.class).isEmpty()) {
                taskFailureReporter.onTaskException(ADDRESS_CHECK_OPERATION_NAME, failure);
                return AddressCheckOutcome.FAILED;
            }
        } else if (isMovedStatus(response.statusCode())) {
            logger.info("Octopus answered the product listing at {} with a 410 or a redirection; the API may have moved: {}",
                        PRODUCTS_HTTP_URL,
                        humanReadableMessageFormattable(failure));
            return AddressCheckOutcome.MOVED;
        }
        logger.info("Checking the Octopus API address failed: {}", humanReadableMessageFormattable(failure));
        return AddressCheckOutcome.FAILED;
    }

    @Override
    public OctopusRegionService region(char regionLetter) {
        checkArgument(MpanRegionResolver.isValidRegion(regionLetter), "Unknown Octopus region letter: %s", regionLetter);
        return regionServices.computeIfAbsent(regionLetter, RegionServiceImpl::new);
    }

    @Override
    public OctopusAccountService account(String accountId, String apiKey) {
        checkArgument(accountId != null && !accountId.isBlank(), "accountId must be non-blank");
        checkArgument(apiKey != null && !apiKey.isBlank(), "apiKey must be non-blank");
        return accountServices.computeIfAbsent(new AccountKey(accountId, apiKey), AccountServiceImpl::new);
    }

    @Override
    public CompletableFuture<List<Product>> listProducts(Instant availableAt) {
        return timedReportingHealth("list Octopus products",
                                    PRODUCTS_TAG,
                                    () -> paginate(url -> openGetCall(url, PRODUCTS_TAG),
                                                   productsUrl(availableAt),
                                                   EXPECTED_PRODUCT_COUNT,
                                                   PRODUCTS_PAGE_TYPE,
                                                   ProductsPage::results,
                                                   createApiHostNextUrlReader(ProductsPage::nextUrl)));
    }

    @Override
    public CompletableFuture<ProductDetails> getProductDetails(String code) {
        return timedReportingHealth("get Octopus product details",
                                    PRODUCT_DETAILS_TAG,
                                    () -> callLoggingResponseBody(openGetCall(PRODUCTS_URL + code + "/", PRODUCT_DETAILS_TAG),
                                                                  PRODUCT_DETAILS_TYPE,
                                                                  DEFAULT_CALL_RETRY_COUNT));
    }

    /// [#reportingHealth(String, Supplier)], timed as one call of the connector's API.
    ///
    /// @param <T> the type of the operation's result
    /// @param tag the API that `operation` calls, and the length of the time range that it requests
    private <T> CompletableFuture<T> timedReportingHealth(String operationName, OctopusRequestTag tag, Supplier<CompletableFuture<T>> operation) {
        return apiMetrics.timeCall(() -> reportingHealth(operationName, operation), tag);
    }

    /// [UpstreamHealthReporting#reportingHealth] with this connector's fixed failure message; every call path in this connector goes through it, except
    /// the check of the API address ([#checkApiAddress()]).
    ///
    /// - A 410 or redirection answer fails the call with an [UpstreamGoneException]. Octopus answers 410 to every caller of an operation that Octopus has
    /// moved to another address. A redirection also fails every caller, as a 410 does, because the client follows no redirect. The failure is therefore
    /// reported as an upstream failure at once and never retried.
    /// - A success is reported as a recovery only while no operation has failed with an [UpstreamGoneException] without succeeding since. A withdrawn
    /// operation therefore stays reported until a call of that operation succeeds.
    /// - While no operation is withdrawn, any success ends a transient outage.
    ///
    /// @param <T> the type of the operation's result
    private <T> CompletableFuture<T> reportingHealth(String operationName, Supplier<CompletableFuture<T>> operation) {
        return UpstreamHealthReporting.reportingHealth(retryableOperationExecutor,
                                                       new OperationHealthHandler(operationName),
                                                       operationName,
                                                       "Octopus API call failed",
                                                       () -> declaringGone(operationName, operation.get()));
    }

    /// @param <T> the type of the future's result
    /// @return a future that completes as `future` does, except that a 410 or redirection answer fails it with an [UpstreamGoneException] caused by that
    ///         answer
    private static <T> CompletableFuture<T> declaringGone(String operationName, CompletableFuture<T> future) {
        return future.exceptionallyCompose(failure -> {
            HttpResponseException response = HttpResponseException.findIn(failure).orElse(null);
            return failedFuture(response != null && isMovedStatus(response.statusCode())
                                ? new UpstreamGoneException("Octopus answered " + response.statusCode() + " to " + operationName + " at " + API_URL.host(),
                                                            failure)
                                : failure);
        });
    }

    /// @return `true` if `status` is a 410 or a redirection, the statuses that Octopus answers to an operation that Octopus has moved
    private static boolean isMovedStatus(int status) {
        return status == GONE_410 || isRedirection(status);
    }

    @VisibleForTesting
    static List<MpanAndMeter> extractMpanAndMeter(OctopusAccountData data) {
        return data.properties().stream()
                   .flatMap(property -> property.electricityMeterPoints().stream())
                   .flatMap(meterPoint -> meterPoint.meters().stream()
                                                    .map(meter -> MpanAndMeter.of(meterPoint.mpan(), meter.serialNumber())))
                   .collect(toImmutableList());
    }

    /// Builds a GET [Call] for an open (no-auth) Octopus endpoint. Suitable as the call-factory parameter for [RestClients#paginate] and for ad-hoc single-shot
    /// fetches that don't need auth headers.
    private Call openGetCall(String url, OctopusRequestTag tag) {
        return loggedCall(new Request.Builder().url(url).get(), tag, null);
    }

    /// Turns the request that `requestBuilder` builds into a [Call] on this connector's HTTP client after one DEBUG log line, so every code path that builds a
    /// [Call] logs the same shape.
    ///
    /// @param tag         the [OctopusCall] and [RangeBucket] that the request's metrics are tagged with
    /// @param loggableUrl what the log line shows in place of the request URL, or `null` to show the URL itself
    private Call loggedCall(Request.Builder requestBuilder, OctopusRequestTag tag, @Nullable StringFormattable loggableUrl) {
        Request request = requestBuilder.tag(HttpRequestMetricTags.class, tag.httpMetricTags()).build();
        logger.debug("Calling {}", loggableUrl == null ? request.url() : loggableUrl);
        return client.newCall(request);
    }

    /// Returns a loggable stand-in for `url`, with `***` in place of every occurrence of each of `personalValues`. The replacement runs only when the
    /// stand-in is written out.
    private static StringFormattable maskPersonalValues(String url, String... personalValues) {
        return appendable -> {
            String maskedUrl = url;
            for (String personalValue : personalValues) {
                maskedUrl = maskedUrl.replace(personalValue, "***");
            }
            Append.to(appendable, maskedUrl);
        };
    }

    @VisibleForTesting
    static String accountUrl(String accountId) {
        // Ends in a slash: Octopus answers the account address without the trailing slash with a redirect, which the client does not follow.
        return BASE_URL + "/accounts/" + accountId + "/";
    }

    @VisibleForTesting
    static String productsUrl(Instant availableAt) {
        return PRODUCTS_URL + "?available_at=" + availableAt;
    }

    /// @param chargesPath the path, relative to the tariff, of the charges to fetch, such as {@value #STANDARD_UNIT_RATES_PATH}
    @VisibleForTesting
    static String tariffChargesUrl(String productCode, String tariffCode, String chargesPath, Instant from, Instant to) {
        return PRODUCTS_URL + productCode + "/electricity-tariffs/" + tariffCode + "/" + chargesPath + pagedPeriodQuery(from, to);
    }

    @VisibleForTesting
    static String consumptionUrl(String mpan, String meterSerial, Instant from, Instant to) {
        return BASE_URL + "/electricity-meter-points/" + mpan + "/meters/" + meterSerial + "/consumption/" + pagedPeriodQuery(from, to);
    }

    /// @return the query that asks for the largest pages of the rows from `from` to `to`
    private static String pagedPeriodQuery(Instant from, Instant to) {
        return "?page_size=" + MAX_PAGE_SIZE + "&period_from=" + from + "&period_to=" + to;
    }

    /// @param <P>           the type of a page
    /// @param nextUrlReader reads the `next` link of a page
    /// @return a function that reads the `next` link of a page and moves it onto the scheme, host and port of [#BASE_URL]. Every page is therefore
    ///         fetched from that host, and an account's credentials are sent to no other host.
    private static <P> Function<P, Optional<String>> createApiHostNextUrlReader(Function<P, Optional<String>> nextUrlReader) {
        return page -> nextUrlReader.apply(page).map(OctopusEnergyImpl::rebaseOnApiHost);
    }

    /// @return `url` with the scheme, host and port of [#BASE_URL]
    private static String rebaseOnApiHost(String url) {
        return HttpUrl.get(url).newBuilder().scheme(API_URL.scheme()).host(API_URL.host()).port(API_URL.port()).build().toString();
    }

    /// @return the number of half-hour slots that `[from, to)` touches, rounded up so that a size hint built from it never undershoots
    private static int expectedHalfHourCount(Instant from, Instant to) {
        return toIntExact(Duration.between(from, to).plus(HALF_HOUR).dividedBy(HALF_HOUR));
    }

    /// The health handler of one operation's calls. It records whether the operation has failed with an [UpstreamGoneException] without succeeding since,
    /// and passes its outcomes to [#healthHandler].
    private final class OperationHealthHandler implements UpstreamHealthHandler {
        private final String operationName;

        OperationHealthHandler(String operationName) {
            this.operationName = checkNotNull(operationName);
        }

        @Override
        public void onFailure(String message, Throwable cause) {
            executor.tryExecute("Octopus operation failed", () -> ifNotStopped(() -> {
                if (!indicatesTransientSharedOutage(cause)) {
                    activeGoneOperationNames.add(operationName);
                }
                healthHandler.onFailure(message, cause);
            }));
        }

        @Override
        public void onSuccess() {
            executor.tryExecute("Octopus operation succeeded", () -> ifNotStopped(() -> {
                activeGoneOperationNames.remove(operationName);
                if (activeGoneOperationNames.isEmpty()) {
                    healthHandler.onSuccess();
                }
            }));
        }
    }

    private record AccountKey(String accountId, String apiKey) {
        @Override
        public String toString() {
            // mask PII
            return "AccountKey[accountId=***, apiKey=***]";
        }
    }

    private final class RegionServiceImpl extends BaseIdempotentCloseable implements OctopusRegionService {
        private final char regionLetter;

        RegionServiceImpl(char regionLetter) {
            this.regionLetter = regionLetter;
        }

        @Override
        public CompletableFuture<List<StandardUnitRate>> getStandardUnitRates(String productCode, String tariffCode, Instant from, Instant to) {
            // At most one row per half hour, Agile's slot length; a banded or flat tariff returns fewer. One slot of headroom is cheap.
            return getUnitRates(STANDARD_UNIT_RATES_PATH,
                                "get Octopus unit rates",
                                OctopusCall.UNIT_RATES,
                                productCode,
                                tariffCode,
                                from,
                                to,
                                expectedHalfHourCount(from, to));
        }

        @Override
        public CompletableFuture<List<StandardUnitRate>> getDayUnitRates(String productCode, String tariffCode, Instant from, Instant to) {
            return getUnitRates("day-unit-rates/",
                                "get Octopus day unit rates",
                                OctopusCall.DAY_UNIT_RATES,
                                productCode,
                                tariffCode,
                                from,
                                to,
                                DAY_OR_NIGHT_RATE_COUNT_HINT);
        }

        @Override
        public CompletableFuture<List<StandardUnitRate>> getNightUnitRates(String productCode, String tariffCode, Instant from, Instant to) {
            return getUnitRates("night-unit-rates/",
                                "get Octopus night unit rates",
                                OctopusCall.NIGHT_UNIT_RATES,
                                productCode,
                                tariffCode,
                                from,
                                to,
                                DAY_OR_NIGHT_RATE_COUNT_HINT);
        }

        private CompletableFuture<List<StandardUnitRate>> getUnitRates(String chargesPath,
                                                                       String operationName,
                                                                       OctopusCall call,
                                                                       String productCode,
                                                                       String tariffCode,
                                                                       Instant from,
                                                                       Instant to,
                                                                       int expectedRateCount) {
            if (tariffRegionMismatch(tariffCode)) {
                return failedFuture(tariffRegionMismatchError(tariffCode));
            }
            String url = tariffChargesUrl(productCode, tariffCode, chargesPath, from, to);
            var tag = new OctopusRequestTag(call, RangeBucket.of(from, to));
            return timedReportingHealth(operationName,
                                        tag,
                                        () -> paginate(pageUrl -> openGetCall(pageUrl, tag),
                                                       url,
                                                       expectedRateCount,
                                                       UNIT_RATES_TYPE,
                                                       StandardUnitRates::rates,
                                                       createApiHostNextUrlReader(StandardUnitRates::nextUrl)));
        }

        @Override
        public CompletableFuture<List<StandingCharge>> getStandingCharges(String productCode, String tariffCode, Instant from, Instant to) {
            if (tariffRegionMismatch(tariffCode)) {
                return failedFuture(tariffRegionMismatchError(tariffCode));
            }
            String url = tariffChargesUrl(productCode, tariffCode, "standing-charges/", from, to);
            var tag = new OctopusRequestTag(OctopusCall.STANDING_CHARGES, RangeBucket.of(from, to));

            // Standing charges change at most a handful of times per tariff per year; a small size hint is enough — overshoot is cheap.
            return timedReportingHealth("get Octopus standing charges",
                                        tag,
                                        () -> paginate(pageUrl -> openGetCall(pageUrl, tag),
                                                       url,
                                                       4,
                                                       STANDING_CHARGES_PAGE_TYPE,
                                                       StandingChargesPage::results,
                                                       createApiHostNextUrlReader(StandingChargesPage::nextUrl)));
        }

        /// Whether `tariffCode` is empty or ends in a letter other than this service's region. A mismatch means that the caller called another region's
        /// service, whose prices belong to a region other than the one the caller expects.
        private boolean tariffRegionMismatch(String tariffCode) {
            return tariffCode.isEmpty() || tariffCode.charAt(tariffCode.length() - 1) != regionLetter;
        }

        private IllegalArgumentException tariffRegionMismatchError(String tariffCode) {
            return new IllegalArgumentException("tariffCode '" + tariffCode + "' is not for region " + regionLetter);
        }

        @Override
        protected void doClose() {
            regionServices.remove(regionLetter, this);
        }
    }

    private final class AccountServiceImpl extends BaseIdempotentCloseable implements OctopusAccountService {
        private final AccountKey key;
        private final ObservableValue<AuthState> authState = ObservableValue.concurrent(
                new AuthState.TransientFailure("Initialising"),
                e -> taskFailureReporter.onTaskException("Delivering the Octopus account authentication state", e));
        /// Forwards into [#authState] only on a *type-level* transition — [AuthState.Success] → [AuthState.Success] and [AuthState.PermanentFailure] →
        /// [AuthState.PermanentFailure] are deduped so subscribers aren't spammed by every successful authenticated call. The CAS inside
        /// [ConcurrentDeduplicatingConsumer] also makes the concurrent case (two [CompletableFuture#whenComplete] callbacks landing on different dispatcher
        /// threads) safe.
        private final Consumer<AuthState> authStateUpdater = new ConcurrentDeduplicatingConsumer<>(
                (previous, next) -> previous.getClass() == next.getClass(), authState);
        private final String accountUrl;
        private final StringFormattable loggableAccountUrl;
        private final RequestBody tokenRequestBody;
        private final RequestBody devicesRequestBody;
        /// The token request that is running, or whose token is in use; `null` before the first request and once Octopus have rejected its token.
        @GuardedBy("OctopusEnergyImpl.this.executor")
        private @Nullable CompletableFuture<KrakenToken> tokenRequest;

        AccountServiceImpl(AccountKey key) {
            this.key = key;
            accountUrl = accountUrl(key.accountId());
            loggableAccountUrl = maskPersonalValues(accountUrl, key.accountId());
            tokenRequestBody = createRequestBody(OBTAIN_TOKEN_MUTATION, ImmutableMap.of(API_KEY_VARIABLE, key.apiKey()));
            devicesRequestBody = createRequestBody(DEVICES_QUERY, ImmutableMap.of(ACCOUNT_NUMBER_VARIABLE, key.accountId()));
        }

        @Override
        public Closeable subscribeToAuthState(Consumer<AuthState> handler) {
            return authState.subscribe(handler);
        }

        @Override
        public CompletableFuture<OctopusAccountData> getAccount() {
            CompletableFuture<OctopusAccountData> future = timedReportingHealth(
                    ACCOUNT_OPERATION_NAME,
                    ACCOUNT_TAG,
                    () -> call(authedGetCall(accountUrl, ACCOUNT_TAG, loggableAccountUrl), ACCOUNT_TYPE, DEFAULT_CALL_RETRY_COUNT, loggableAccountUrl));
            future.whenComplete(this::updateAuthStateFromOutcome);
            return future;
        }

        @Override
        public CompletableFuture<List<MpanAndMeter>> getMpanAndMeter() {
            return getAccount().thenApply(OctopusEnergyImpl::extractMpanAndMeter);
        }

        @Override
        public CompletableFuture<List<ConsumptionRow>> getConsumption(String mpan, String meterSerial, Instant from, Instant to) {
            checkMpan(mpan);
            checkArgument(meterSerial != null && !meterSerial.isBlank(), "meterSerial must be non-blank");
            String url = consumptionUrl(mpan, meterSerial, from, to);
            // Half-hour slots — one row per slot.
            int expectedSlotCount = expectedHalfHourCount(from, to);
            var tag = new OctopusRequestTag(OctopusCall.CONSUMPTION, RangeBucket.of(from, to));
            // Consumption rows are personal data and the page URLs carry the MPAN and meter serial, so neither reaches a log line or a failure message.
            CompletableFuture<List<ConsumptionRow>> future = timedReportingHealth(
                    "get Octopus consumption",
                    tag,
                    () -> paginate(pageUrl -> fetchConsumptionPage(pageUrl, tag, mpan, meterSerial),
                                   url,
                                   expectedSlotCount,
                                   ConsumptionPage::results,
                                   createApiHostNextUrlReader(ConsumptionPage::nextUrl)));
            future.whenComplete(this::updateAuthStateFromOutcome);
            return future;
        }

        private CompletableFuture<ConsumptionPage> fetchConsumptionPage(String pageUrl, OctopusRequestTag tag, String mpan, String meterSerial) {
            StringFormattable loggablePageUrl = maskPersonalValues(pageUrl, mpan, meterSerial);
            return call(authedGetCall(pageUrl, tag, loggablePageUrl), CONSUMPTION_PAGE_TYPE, DEFAULT_CALL_RETRY_COUNT, loggablePageUrl);
        }

        /// Subscribed to every authenticated call's outcome. On a 401 or 403 anywhere in the cause chain (the bound api key is no longer valid), transitions
        /// [#authState] to [AuthState.PermanentFailure]; on a successful response, to [AuthState.Success]. A transient failure (5xx, network) leaves the auth
        /// state unchanged: the bound credentials may still be valid; the call just couldn't get through. Pushes go through [#authStateUpdater] so
        /// identical-type transitions are deduped and subscribers only see real state changes.
        ///
        /// @param resultOrNull    the call's result, or `null` when the call failed
        /// @param throwableOrNull why the call failed, or `null` when it succeeded
        private void updateAuthStateFromOutcome(@Nullable Object resultOrNull, @Nullable Throwable throwableOrNull) {
            if (throwableOrNull == null) {
                authStateUpdater.accept(AuthState.Success.AUTHENTICATED);
                return;
            }
            if (HttpResponseException.findIn(throwableOrNull)
                                     .filter(httpResponse -> httpResponse.statusCode() == UNAUTHORIZED_401 || httpResponse.statusCode() == FORBIDDEN_403)
                                     .isPresent()) {
                authStateUpdater.accept(new AuthState.PermanentFailure(humanReadableMessage(throwableOrNull)));
            }
        }

        /// Builds a GET [Call] for a URL that requires this account's Basic-auth credentials; every authenticated Octopus endpoint takes the same
        /// `Authorization: Basic …` header.
        ///
        /// @param loggableUrl what the log line shows in place of `url`
        private Call authedGetCall(String url, OctopusRequestTag tag, StringFormattable loggableUrl) {
            return loggedCall(new Request.Builder()
                                      .url(url)
                                      .header(AUTHORIZATION,
                                              "Basic " + base64().encode(key.apiKey().getBytes(StandardCharsets.US_ASCII)))
                                      .tag(RoutineHttpStatuses.class, ACCOUNT_REQUEST_ROUTINE_STATUSES)
                                      .get(),
                              tag,
                              loggableUrl);
        }

        @Override
        public CompletableFuture<List<CostedReading>> getCostedConsumption(String mpan, Instant from, Instant lastSlotStart) {
            checkMpan(mpan);
            checkArgument(!lastSlotStart.isBefore(from), "lastSlotStart must not be before from");
            // Octopus list the readings that start before endAt, so endAt is the end of the last slot.
            ImmutableMap<String, String> rangeValuesByVariableName = createReadingsVariables(mpan, from, lastSlotStart.plus(HALF_HOUR));
            var readings = ImmutableList.<CostedReading>builderWithExpectedSize(expectedHalfHourCount(from, lastSlotStart));
            var tag = new OctopusRequestTag(OctopusCall.COSTED_CONSUMPTION, RangeBucket.of(from, lastSlotStart.plus(HALF_HOUR)));
            return apiMetrics.timeCall(
                    () -> forEachPage((RequestBody body) -> queryReadings(COSTED_CONSUMPTION_OPERATION_NAME, tag, body, readings::add),
                                      createRequestBody(READINGS_QUERY, rangeValuesByVariableName),
                                      _ -> {},
                                      cursors -> cursors.nextPageCursor()
                                                        .map(cursor -> createRequestBody(READINGS_QUERY,
                                                                                         withVariable(rangeValuesByVariableName, AFTER_VARIABLE, cursor))))
                            .thenApply(_ -> readings.build()),
                    tag);
        }

        /// Reads the pages from the latest back, and stops after the first page that holds a priced reading. A page lists its readings in time order, so the
        /// last priced reading of that page is the latest.
        @Override
        public CompletableFuture<Optional<CostedReading>> getLatestCostedReading(String mpan, Instant since, Instant until) {
            checkMpan(mpan);
            checkArgument(since.isBefore(until), "since must be before until");
            ImmutableMap<String, String> rangeValuesByVariableName = createReadingsVariables(mpan, since, until);
            // Written and read by one page's call at a time, as forEachPage reads each page after the previous one.
            var latestCostedReading = new MutableReference<@Nullable CostedReading>();
            var tag = new OctopusRequestTag(OctopusCall.LATEST_COSTED_READING, RangeBucket.of(since, until));
            return apiMetrics.timeCall(
                    () -> forEachPage((RequestBody body) -> queryReadings(LATEST_COSTED_READING_OPERATION_NAME,
                                                                          tag,
                                                                          body,
                                                                          reading -> {
                                                                              if (!reading.lines().isEmpty()) {
                                                                                  latestCostedReading.set(reading);
                                                                              }
                                                                          }),
                                      createRequestBody(LATEST_READINGS_QUERY, rangeValuesByVariableName),
                                      _ -> {},
                                      cursors -> latestCostedReading.get() != null
                                                 ? Optional.empty()
                                                 : cursors.previousPageCursor()
                                                          .map(cursor -> createRequestBody(LATEST_READINGS_QUERY,
                                                                                           withVariable(rangeValuesByVariableName, BEFORE_VARIABLE, cursor))))
                            .thenApply(_ -> Optional.ofNullable(latestCostedReading.get())),
                    tag);
        }

        private static void checkMpan(String mpan) {
            checkArgument(mpan != null && !mpan.isBlank(), "mpan must be non-blank");
        }

        /// @return the variables of a readings query for the meter point `mpan` and the readings that start in `[startAt, endAt)`
        private ImmutableMap<String, String> createReadingsVariables(String mpan, Instant startAt, Instant endAt) {
            return ImmutableMap.of(ACCOUNT_NUMBER_VARIABLE, key.accountId(),
                                   MPAN_VARIABLE, mpan,
                                   START_AT_VARIABLE, startAt.toString(),
                                   END_AT_VARIABLE, endAt.toString());
        }

        private static ImmutableMap<String, String> withVariable(ImmutableMap<String, String> valuesByVariableName, String name, String value) {
            return ImmutableMap.<String, String>builderWithExpectedSize(valuesByVariableName.size() + 1)
                               .putAll(valuesByVariableName)
                               .put(name, value)
                               .buildOrThrow();
        }

        @Override
        public CompletableFuture<List<SmartFlexDeviceStatus>> getSmartFlexDevices() {
            return apiMetrics.timeCall(() -> withTokenRetry(token -> post(SMART_FLEX_DEVICES_OPERATION_NAME,
                                                                          DEVICES_TAG,
                                                                          DEVICES_LOGGABLE_URL,
                                                                          devicesRequestBody,
                                                                          token,
                                                                          KrakenGraphQlCalls::readDevices)),
                                       DEVICES_TAG);
        }

        /// Sends the readings request `body` with this account's token. When Octopus reject the token, this method obtains a new token and sends the
        /// request once more.
        ///
        /// @param readingSink receives each reading of the page that the answer holds, in time order
        /// @return the cursors of the pages either side of the page that the answer holds
        private CompletableFuture<ReadingsPageCursors> queryReadings(String operationName,
                                                                     OctopusRequestTag tag,
                                                                     RequestBody body,
                                                                     Consumer<? super CostedReading> readingSink) {
            return withTokenRetry(token -> postReadings(operationName, tag, body, token, readingSink));
        }

        /// Makes `call` with this account's token. When Octopus reject the token, this method obtains a new token and makes `call` once more.
        ///
        /// @param <T>  the type of the call's value
        /// @param call sends a GraphQL request with the token that is its argument
        private <T> CompletableFuture<T> withTokenRetry(Function<KrakenToken, CompletableFuture<T>> call) {
            return currentToken().thenCompose(token -> call.apply(token).exceptionallyCompose(
                    failure -> isTokenRejection(failure) ? renewToken(token).thenCompose(call) : failedFuture(failure)));
        }

        private CompletableFuture<KrakenToken> currentToken() {
            return executor.submitOrFail(this::reuseOrRequestToken).thenCompose(request -> request);
        }

        private CompletableFuture<ReadingsPageCursors> postReadings(String operationName,
                                                                    OctopusRequestTag tag,
                                                                    RequestBody body,
                                                                    KrakenToken token,
                                                                    Consumer<? super CostedReading> readingSink) {
            return post(operationName,
                        tag,
                        READINGS_LOGGABLE_URL,
                        body,
                        token,
                        (readingsOperationName, answer) -> readReadingsPage(readingsOperationName, answer, readingSink));
        }

        private static boolean isTokenRejection(Throwable failure) {
            return findInCausalChain(failure, KrakenGraphQlException.class).filter(KrakenGraphQlException::isTokenRejection).isPresent();
        }

        /// Discards the token request whose token is `rejectedToken`, so that later requests obtain a new token.
        ///
        /// @return a new token request, or the token request that has already replaced the request whose token is `rejectedToken`
        private CompletableFuture<KrakenToken> renewToken(KrakenToken rejectedToken) {
            return executor.submitOrFail(() -> {
                CompletableFuture<KrakenToken> request = tokenRequest;
                assert request != null : "a token request is in use once a query has been sent with its token";
                if (obtainedToken(request) == rejectedToken) {
                    tokenRequest = null;
                }
                return reuseOrRequestToken();
            }).thenCompose(request -> request);
        }

        /// @return the latest token request, if that request is running or the current time is before its token's [KrakenToken#renewalTime()]; otherwise a
        ///         new token request, which becomes the latest token request
        private CompletableFuture<KrakenToken> reuseOrRequestToken() {
            CompletableFuture<KrakenToken> request = tokenRequest;
            if (request != null) {
                KrakenToken token = obtainedToken(request);
                if (!request.isDone() || token != null && timeProvider.currentInstant().isBefore(token.renewalTime())) {
                    return request;
                }
            }
            CompletableFuture<KrakenToken> newRequest = post(TOKEN_OPERATION_NAME,
                                                             KRAKEN_TOKEN_TAG,
                                                             TOKEN_LOGGABLE_URL,
                                                             tokenRequestBody,
                                                             null,
                                                             KrakenGraphQlCalls::readToken);
            tokenRequest = newRequest;
            return newRequest;
        }

        /// @return the token that `request` obtained; `null` while `request` runs, and once it has failed or been cancelled
        private static @Nullable KrakenToken obtainedToken(CompletableFuture<KrakenToken> request) {
            return switch (request.state()) {
                case SUCCESS -> request.resultNow();
                case RUNNING, FAILED, CANCELLED -> null;
            };
        }

        /// Sends the GraphQL request `body` through [OctopusEnergyImpl#reportingHealth(String, Supplier)], skipping [#updateAuthStateFromOutcome].
        ///
        /// @param <T>          the type of the value that `answerReader` reads
        /// @param token        authenticates the request; `null` for the request that obtains a token
        /// @param answerReader reads the call's value from `operationName` and the text of the answer that Octopus send
        private <T> CompletableFuture<T> post(String operationName,
                                              OctopusRequestTag tag,
                                              StringFormattable loggableUrl,
                                              RequestBody body,
                                              @Nullable KrakenToken token,
                                              BiFunction<String, String, T> answerReader) {
            return reportingHealth(operationName,
                                   () -> call(createGraphQlCall(body, tag, token, loggableUrl),
                                              Function.identity(),
                                              DEFAULT_CALL_RETRY_COUNT,
                                              loggableUrl,
                                              ERROR_CODE_EXTRACTOR)
                                           .exceptionallyCompose(failure -> failedFuture(toKrakenGraphQlFailure(operationName, failure)))
                                           .thenApply(answer -> answerReader.apply(operationName, answer)));
        }

        /// @param token authenticates the request; `null` for the request that obtains a token
        private Call createGraphQlCall(RequestBody body, OctopusRequestTag tag, @Nullable KrakenToken token, StringFormattable loggableUrl) {
            Request.Builder requestBuilder = new Request.Builder().url(GRAPHQL_URL).post(body);
            if (token != null) {
                requestBuilder.header(AUTHORIZATION, token.value());
            }
            return loggedCall(requestBuilder, tag, loggableUrl);
        }

        @Override
        protected void doClose() {
            accountServices.remove(key, this);
        }
    }

    /// Qualifies the dependencies this connector consumes, so the bindings never collide with unannotated ones of the same type in the
    /// parent injector or in a sibling connector.
    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Dependency {
    }
}
