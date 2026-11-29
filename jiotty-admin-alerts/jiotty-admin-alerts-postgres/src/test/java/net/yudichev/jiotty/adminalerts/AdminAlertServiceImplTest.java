package net.yudichev.jiotty.adminalerts;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.inject.Provider;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.QueueFullException;
import net.yudichev.jiotty.common.async.RejectingSchedulingExecutor;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.SingleThreadedSchedulingExecutor;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.testutil.LogCapture;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainMigrator;
import net.yudichev.jiotty.persistence.domain.PersistenceDomainServiceImpl;
import net.yudichev.jiotty.persistence.test.EmbeddedPostgresExtension;
import net.yudichev.jiotty.persistence.test.UsingEmbeddedPostgres;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;

import static java.util.concurrent.TimeUnit.SECONDS;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.Mockito.verify;

@UsingEmbeddedPostgres
@ExtendWith(MockitoExtension.class)
class AdminAlertServiceImplTest {
    private static final Instant T0 = Instant.parse("2026-04-15T10:00:00Z");
    private static final Duration ONE_MINUTE = Duration.ofMinutes(1);
    private static final String CURRENT_PID = String.valueOf(ProcessHandle.current().pid());

    @RegisterExtension
    private static final EmbeddedPostgresExtension postgres = new EmbeddedPostgresExtension();

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
    @Mock
    private ApplicationLifecycleControl lifecycleControl;
    private ProgrammableClock clock;
    private SingleThreadedSchedulingExecutor executor;
    private RejectingSchedulingExecutor rejectingExecutor;
    private PersistenceDomainServiceImpl domainService;
    private DataSourceFactory dataSourceFactory;
    private AdminAlertServiceImpl service;

    @BeforeEach
    void setUp() {
        setUpService(100, 100);
    }

    @AfterEach
    void tearDown() {
        // [PersistenceDomainServiceImpl] closes its pool on the executor, which a test may have left rejecting.
        if (rejectingExecutor != null) {
            rejectingExecutor.emptyQueue();
        }
        Closeable.closeIfNotNull(service == null ? null : service::stop, domainService == null ? null : domainService::stop, executor);
    }

    private void setUpService(int maxBundles, int maxEventsPerBundle) {
        Closeable.closeIfNotNull(service == null ? null : service::stop, domainService == null ? null : domainService::stop, executor);
        clock = new ProgrammableClock();
        clock.setTime(T0);
        executor = new SingleThreadedSchedulingExecutor("admin-alerts-test");
        rejectingExecutor = new RejectingSchedulingExecutor(executor);
        Provider<SchedulingExecutor> executorProvider = () -> rejectingExecutor;
        dataSourceFactory = postgres.dataSourceFactory();
        domainService = new PersistenceDomainServiceImpl(dataSourceFactory,
                                                         executorProvider,
                                                         new ListenerBackedTaskExceptionHandlerRegistry(),
                                                         lifecycleControl,
                                                         "admin-alerts-test");
        domainService.start();
        service = new AdminAlertServiceImpl(executorProvider,
                                            domainService,
                                            clock,
                                            2,
                                            AdminAlertSchema.DEFAULT_DOMAIN_NAME,
                                            PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                            maxBundles,
                                            maxEventsPerBundle,
                                            meterRegistry);
        service.start();
        // The schema step runs on the executor; a test reading the store directly reads after the schema step has run.
        flush();
    }

    @Test
    void raise_whenTheDomainFailedToInitialise_countsAFailureAndPanics() {
        // A store that a newer build migrated past this build's target version.
        postgres.setSchemaVersion(AdminAlertSchema.DEFAULT_DOMAIN_NAME, 99);
        setUpService(100, 100);

        service.raise(AdminAlertSeverity.ERROR, "Tesla auth failed", "first failure");
        flush();

        assertThat(meterRegistry.get("admin_alert_raise_failures_total").counter().count()).isEqualTo(1.0);
        verify(lifecycleControl).panic(anyString(), isA(UnsupportedOperationException.class));
    }

    @Test
    void raise_newAlert_insertsBundleWithOneEventAndPidLabel() {
        String key = service.raise(AdminAlertSeverity.ERROR, "Tesla auth failed", "first failure");
        flush();

        AdminAlert alert = findByKey(key).orElseThrow();
        assertThat(alert.id()).startsWith("a");
        assertThat(alert.title()).isEqualTo("Tesla auth failed");
        assertThat(alert.severity()).isEqualTo(AdminAlertSeverity.ERROR);
        assertThat(alert.labels()).containsEntry("pid", CURRENT_PID);
        assertThat(alert.firstSeenAt()).isEqualTo(T0);
        assertThat(alert.lastSeenAt()).isEqualTo(T0);
        assertThat(alert.eventCount()).isEqualTo(1);
        assertThat(alert.resolvedAt()).isEmpty();
        assertThat(alert.key()).startsWith("auto:");
        assertThat(selectEvents(alert.id())).satisfiesExactly(event -> {
            assertThat(event.occurredAt()).isEqualTo(T0);
            assertThat(event.description()).isEqualTo("first failure");
        });
    }

    @Test
    void raise_sameKey_appendsEventAndBumpsCounter() {
        AdminAlertData data1 = data("Tesla auth failed", "first failure", AdminAlertSeverity.ERROR, Map.of("category", "Tesla"));
        String firstKey = service.raise(data1);
        flush();
        String firstId = findByKey(firstKey).orElseThrow().id();

        clock.setTime(T0.plus(ONE_MINUTE));
        AdminAlertData data2 = data("Tesla auth failed", "second failure", AdminAlertSeverity.ERROR, Map.of("category", "Tesla"));
        String secondKey = service.raise(data2);
        flush();

        assertThat(secondKey).isEqualTo(firstKey);
        AdminAlert alert = findByKey(secondKey).orElseThrow();
        assertThat(alert.id()).isEqualTo(firstId);
        assertThat(alert.firstSeenAt()).isEqualTo(T0);
        assertThat(alert.lastSeenAt()).isEqualTo(T0.plus(ONE_MINUTE));
        assertThat(alert.eventCount()).isEqualTo(2);
        assertThat(selectEvents(firstId)).satisfiesExactly(
                event -> {
                    assertThat(event.occurredAt()).isEqualTo(T0);
                    assertThat(event.description()).isEqualTo("first failure");
                },
                event -> {
                    assertThat(event.occurredAt()).isEqualTo(T0.plus(ONE_MINUTE));
                    assertThat(event.description()).isEqualTo("second failure");
                });
    }

    @Test
    void raise_differentLabels_producesDistinctBundles() {
        String key1 = service.raise(data("MQTT down", "d", AdminAlertSeverity.ERROR, Map.of("category", "Tesla")));
        String key2 = service.raise(data("MQTT down", "d", AdminAlertSeverity.ERROR, Map.of("category", "mqtt")));
        flush();

        assertThat(key2).isNotEqualTo(key1);
        AdminAlert a1 = findByKey(key1).orElseThrow();
        AdminAlert a2 = findByKey(key2).orElseThrow();
        assertThat(a1.id()).isNotEqualTo(a2.id());
    }

    @Test
    void raise_callerSuppliesPidLabel_frameworkValueWins() {
        String key = service.raise(data("title", "d", AdminAlertSeverity.ERROR, Map.of("pid", "999999")));
        flush();

        AdminAlert alert = findByKey(key).orElseThrow();
        assertThat(alert.labels()).containsEntry("pid", CURRENT_PID);
    }

    /// A caller can resolve an alert by the [AdminAlertKeys#derive] of the title, severity and labels it raised the alert with.
    @Test
    void resolve_byTheKeyDerivedFromTheCallersOwnLabels_resolvesTheAlert() {
        String title = "MQTT down";
        Map<String, String> labels = Map.of("category", "mqtt");
        service.raise(data(title, "d", AdminAlertSeverity.ERROR, labels));
        flush();
        String derivedKey = AdminAlertKeys.derive(title, AdminAlertSeverity.ERROR, labels);

        service.resolve(derivedKey, "cleared");
        flush();

        assertThat(findByKey(derivedKey).orElseThrow().resolvedAt()).isPresent();
    }

    /// A request whose task the full executor rejects fails its future.
    @Test
    void requestsTheExecutorRejectsFailTheirFutures() {
        rejectingExecutor.fillQueue();

        assertThat(List.of(service.resolveById("a1", "admin@example.com", Optional.empty()),
                           service.deleteResolvedOlderThan(Duration.ofDays(1)),
                           service.deleteByLabel("userId", "u1")))
                .allSatisfy(future -> assertThat(future).failsWithin(Duration.ZERO)
                                                        .withThrowableThat()
                                                        .havingRootCause()
                                                        .isInstanceOf(RejectedExecutionException.class));
    }

    @Test
    void aResolveTheFullExecutorRejectsIsLoggedAtWarn() {
        rejectingExecutor.fillQueue();

        try (LogCapture log = LogCapture.capture(AdminAlertServiceImpl.class, Level.WARN)) {
            service.resolve("auto:key", "cleared");

            assertThat(log.lines()).singleElement()
                                   .satisfies(line -> assertThat(line.message()).isEqualTo("Failed to resolve alert with key auto:key"))
                                   .satisfies(line -> assertThat(line.thrown()).anyMatch(thrown -> thrown.startsWith(QueueFullException.class.getName())));
        }
    }

    @Test
    void raise_clockAdvancesBeforeTheWriteRuns_recordsTheInstantTheAlertWasRaised() {
        AdminAlertData data = data("title", "ignored", AdminAlertSeverity.ERROR, Map.of());

        clock.setTime(T0);
        String key = service.raise(data.withDescription("e1"));
        clock.setTime(T0.plus(ONE_MINUTE));
        service.raise(data.withDescription("e2"));
        flush();

        AdminAlert alert = findByKey(key).orElseThrow();
        assertThat(selectEvents(alert.id()))
                .extracting(EventRow::occurredAt)
                .containsExactly(T0, T0.plus(ONE_MINUTE));
    }

    @Test
    void raise_overMaxEventsPerBundle_dropsOldestEvent() {
        setUpService(100, 3);
        AdminAlertData data = data("title", "ignored", AdminAlertSeverity.ERROR, Map.of());

        clock.setTime(T0);
        String key = service.raise(data.withDescription("e1"));
        clock.setTime(T0.plus(ONE_MINUTE));
        service.raise(data.withDescription("e2"));
        clock.setTime(T0.plus(ONE_MINUTE.multipliedBy(2)));
        service.raise(data.withDescription("e3"));
        clock.setTime(T0.plus(ONE_MINUTE.multipliedBy(3)));
        service.raise(data.withDescription("e4"));
        flush();

        AdminAlert alert = findByKey(key).orElseThrow();
        assertThat(alert.eventCount()).isEqualTo(4);
        assertThat(selectEvents(alert.id()))
                .extracting(EventRow::description)
                .containsExactly("e2", "e3", "e4");
    }

    @Test
    void raise_overMaxBundles_dropsOldestBundleAndCascadesEvents() {
        setUpService(2, 100);
        clock.setTime(T0);
        String oldestKey = service.raise(data("title-1", "d1", AdminAlertSeverity.ERROR, Map.of()));
        flush();
        String oldestId = findByKey(oldestKey).orElseThrow().id();
        clock.setTime(T0.plus(ONE_MINUTE));
        String middleKey = service.raise(data("title-2", "d2", AdminAlertSeverity.ERROR, Map.of()));
        clock.setTime(T0.plus(ONE_MINUTE.multipliedBy(2)));
        String newestKey = service.raise(data("title-3", "d3", AdminAlertSeverity.ERROR, Map.of()));
        flush();

        assertThat(findByKey(oldestKey)).isEmpty();
        assertThat(findByKey(middleKey)).isPresent();
        assertThat(findByKey(newestKey)).isPresent();
        // FK CASCADE: events for the evicted bundle are gone too.
        assertThat(selectEvents(oldestId)).isEmpty();
    }

    @Test
    void resolve_setsResolvedFieldsAndAllowsReRaiseAsFreshBundle() {
        String firstKey = service.raise(data("title", "first", AdminAlertSeverity.ERROR, Map.of()));
        flush();
        String firstId = findByKey(firstKey).orElseThrow().id();

        clock.setTime(T0.plus(ONE_MINUTE));
        service.resolve(firstKey, "no longer firing");
        flush();
        AdminAlert resolvedAlert = findByKey(firstKey).orElseThrow();
        assertThat(resolvedAlert.resolvedAt()).contains(T0.plus(ONE_MINUTE));
        assertThat(resolvedAlert.resolvedBy()).contains("system");
        assertThat(resolvedAlert.resolutionNote()).contains("no longer firing");

        clock.setTime(T0.plus(ONE_MINUTE.multipliedBy(2)));
        String secondKey = service.raise(data("title", "first", AdminAlertSeverity.ERROR, Map.of()));
        flush();
        assertThat(secondKey).isEqualTo(firstKey);
        String secondId = findByKey(secondKey).orElseThrow().id();
        assertThat(secondId).isNotEqualTo(firstId);
    }

    @Test
    void resolve_keepsEventsVisible() {
        String key = service.raise(data("title", "e1", AdminAlertSeverity.ERROR, Map.of()));
        clock.setTime(T0.plus(ONE_MINUTE));
        service.raise(data("title", "e2", AdminAlertSeverity.ERROR, Map.of()));
        flush();
        String id = findByKey(key).orElseThrow().id();

        clock.setTime(T0.plus(ONE_MINUTE.multipliedBy(2)));
        service.resolve(key, "note");
        flush();

        assertThat(selectEvents(id)).extracting(EventRow::description).containsExactly("e1", "e2");
    }

    @Test
    void resolve_alreadyResolved_keepsTheFirstResolution() {
        String key = service.raise(data("title", "desc", AdminAlertSeverity.ERROR, Map.of()));
        clock.setTime(T0.plus(ONE_MINUTE));
        service.resolve(key, "first");
        flush();

        clock.setTime(T0.plus(ONE_MINUTE.multipliedBy(2)));
        service.resolve(key, "second");
        flush();

        AdminAlert alert = findByKey(key).orElseThrow();
        assertThat(alert.resolvedAt()).contains(T0.plus(ONE_MINUTE));
        assertThat(alert.resolutionNote()).contains("first");
    }

    @Test
    void resolveById_unknown_returnsUnknownOutcome() {
        assertThat(await(service.resolveById("a-missing", "alice@example.com", Optional.empty())))
                .isEqualTo(AdminAlertService.ResolveByIdOutcome.UNKNOWN);
    }

    @Test
    void resolveById_alreadyResolved_returnsAlreadyResolvedOutcome() {
        String key = service.raise(data("title", "desc", AdminAlertSeverity.ERROR, Map.of()));
        flush();
        String id = findByKey(key).orElseThrow().id();
        service.resolve(key, "note");

        assertThat(await(service.resolveById(id, "alice@example.com", Optional.empty())))
                .isEqualTo(AdminAlertService.ResolveByIdOutcome.ALREADY_RESOLVED);
    }

    @Test
    void resolveById_active_marksResolvedWithProvidedFields() {
        String key = service.raise(data("title", "desc", AdminAlertSeverity.ERROR, Map.of()));
        flush();
        String id = findByKey(key).orElseThrow().id();

        clock.setTime(T0.plus(ONE_MINUTE));
        assertThat(await(service.resolveById(id, "alice@example.com", Optional.of("manual"))))
                .isEqualTo(AdminAlertService.ResolveByIdOutcome.RESOLVED);

        AdminAlert alert = findByKey(key).orElseThrow();
        assertThat(alert.resolvedAt()).contains(T0.plus(ONE_MINUTE));
        assertThat(alert.resolvedBy()).contains("alice@example.com");
        assertThat(alert.resolutionNote()).contains("manual");
    }

    @Test
    void deleteResolvedOlderThan_deletesOnlyOldResolvedRowsAndCascadesEvents() {
        String activeKey = service.raise(data("active", "d", AdminAlertSeverity.ERROR, Map.of("category", "active")));
        String recentKey = service.raise(data("recent", "d", AdminAlertSeverity.ERROR, Map.of("category", "recent")));
        String oldKey = service.raise(data("old", "d", AdminAlertSeverity.ERROR, Map.of("category", "old")));
        flush();
        String resolvedOldId = findByKey(oldKey).orElseThrow().id();

        clock.setTime(T0.plus(Duration.ofDays(10)));
        service.resolve(oldKey, "note");
        flush();
        clock.setTime(T0.plus(Duration.ofDays(200)));
        service.resolve(recentKey, "note");
        flush();

        clock.setTime(T0.plus(Duration.ofDays(201)));
        Integer deleted = await(service.deleteResolvedOlderThan(Duration.ofDays(180)));

        assertThat(deleted).isEqualTo(1);
        assertThat(findByKey(oldKey)).isEmpty();
        assertThat(findByKey(recentKey)).isPresent();
        assertThat(findByKey(activeKey)).isPresent();
        assertThat(selectEvents(resolvedOldId)).isEmpty();
    }

    @Test
    void deleteResolvedOlderThan_zeroOrNegative_throws() {
        assertThatThrownBy(() -> service.deleteResolvedOlderThan(Duration.ZERO)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.deleteResolvedOlderThan(Duration.ofMinutes(-1))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void deleteByLabel_deletesEveryAlertCarryingTheValueAndCascadesEvents() {
        String minesKey = service.raise(data("first", "d", AdminAlertSeverity.ERROR, Map.of("userId", "u-1")));
        String minesOtherKey = service.raise(data("second", "d", AdminAlertSeverity.WARNING, Map.of("userId", "u-1")));
        String theirsKey = service.raise(data("third", "d", AdminAlertSeverity.ERROR, Map.of("userId", "u-2")));
        String unlabelledKey = service.raise(data("fourth", "d", AdminAlertSeverity.ERROR, Map.of()));
        flush();
        String minesId = findByKey(minesKey).orElseThrow().id();

        Integer deleted = await(service.deleteByLabel("userId", "u-1"));

        assertThat(deleted).isEqualTo(2);
        assertThat(findByKey(minesKey)).isEmpty();
        assertThat(findByKey(minesOtherKey)).isEmpty();
        assertThat(findByKey(theirsKey)).isPresent();
        assertThat(findByKey(unlabelledKey)).isPresent();
        assertThat(selectEvents(minesId)).isEmpty();
    }

    /// The retention horizon reaches resolved alerts only, so erasure has to take the unresolved ones too — otherwise an alert nobody resolved outlives the
    /// account it names.
    @Test
    void deleteByLabel_takesUnresolvedAlertsToo() {
        String activeKey = service.raise(data("active", "d", AdminAlertSeverity.ERROR, Map.of("userId", "u-1")));
        String resolvedKey = service.raise(data("resolved", "d", AdminAlertSeverity.ERROR, Map.of("userId", "u-1")));
        flush();
        service.resolve(resolvedKey, "note");

        assertThat(await(service.deleteByLabel("userId", "u-1"))).isEqualTo(2);
        assertThat(findByKey(activeKey)).isEmpty();
        assertThat(findByKey(resolvedKey)).isEmpty();
    }

    /// Containment matches key and value whole, so a value that merely starts with the argument, or the right value under a different key, is left alone.
    @ParameterizedTest
    @CsvSource({"u-10, userId, u-1", "u-1, category, u-1"})
    void deleteByLabel_matchesKeyAndValueWhole(String storedUserId, String queryName, String queryValue) {
        String key = service.raise(data("title", "d", AdminAlertSeverity.ERROR, Map.of("userId", storedUserId)));
        flush();

        assertThat(await(service.deleteByLabel(queryName, queryValue))).isZero();
        assertThat(findByKey(key)).isPresent();
    }

    @Test
    void deleteByLabel_blankArgument_throws() {
        assertThatThrownBy(() -> service.deleteByLabel("", "u-1")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.deleteByLabel("userId", " ")).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @EnumSource(AdminAlertSeverity.class)
    void severityRoundTripsThroughEnumColumn(AdminAlertSeverity severity) {
        AdminAlertData data = data("title-" + severity.name(), "d", severity, Map.of("category", "test"));
        String key = service.raise(data);
        flush();

        AdminAlert alert = findByKey(key).orElseThrow();
        assertThat(alert.severity()).isEqualTo(severity);
    }

    @Test
    void rejectsInvalidSchemaVersion() {
        assertThatThrownBy(() -> new AdminAlertServiceImpl(() -> executor,
                                                           domainService,
                                                           clock,
                                                           0,
                                                           AdminAlertSchema.DEFAULT_DOMAIN_NAME,
                                                           PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                           100,
                                                           100,
                                                           meterRegistry))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void rejectsInvalidCaps() {
        assertThatThrownBy(() -> new AdminAlertServiceImpl(() -> executor,
                                                           domainService,
                                                           clock,
                                                           2,
                                                           AdminAlertSchema.DEFAULT_DOMAIN_NAME,
                                                           PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                           0,
                                                           100,
                                                           meterRegistry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new AdminAlertServiceImpl(() -> executor,
                                                           domainService,
                                                           clock,
                                                           2,
                                                           AdminAlertSchema.DEFAULT_DOMAIN_NAME,
                                                           PersistenceDomainMigrator.FAIL_ON_MIGRATION,
                                                           100,
                                                           0,
                                                           meterRegistry))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private void flush() {
        getAsUnchecked(() -> executor.submit(() -> {}).get(10, SECONDS));
    }

    private Optional<AdminAlert> findByKey(String key) {
        return getAsUnchecked(() -> service.findByKey(key).get(10, SECONDS));
    }

    private List<EventRow> selectEvents(String alertId) {
        var rows = new ArrayList<EventRow>();
        try (Connection connection = dataSourceFactory.create().getConnection();
             PreparedStatement stmt = connection.prepareStatement(
                     "SELECT occurred_at, description FROM admin_alerts_alert_event WHERE alert_id = ? ORDER BY occurred_at ASC, id ASC")) {
            stmt.setString(1, alertId);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    rows.add(new EventRow(rs.getTimestamp(1).toInstant(), rs.getString(2)));
                }
            }
        } catch (SQLException e) {
            throw new RuntimeException(e);
        }
        return rows;
    }

    /// Callers raise from catch blocks that must go on to complete a request or rethrow, so a stopped service answers with the same key it would have returned
    /// while running, and counts the loss. See [AdminAlertService#raise]'s `@implSpec`.
    @Test
    void raiseOnAStoppedServiceReturnsTheKeyAndCountsTheLoss() {
        AdminAlertData alertData = data("Gone", "d", AdminAlertSeverity.ERROR, Map.of());
        String keyWhileStarted = service.raise(alertData);
        flush();

        // This test owns the stop, so it clears the field tearDown would stop again.
        AdminAlertServiceImpl stopped = service;
        service = null;
        stopped.stop();

        assertThat(stopped.raise(alertData)).isEqualTo(keyWhileStarted);
        assertThat(meterRegistry.get("admin_alert_raise_failures_total").counter().count()).isEqualTo(1.0);
    }

    private static <T> T await(CompletableFuture<T> future) {
        return getAsUnchecked(() -> future.get(10, SECONDS));
    }

    private static AdminAlertData data(String title, String description, AdminAlertSeverity severity, Map<String, String> labels) {
        return AdminAlertData.builder()
                             .setTitle(title)
                             .setDescription(description)
                             .setSeverity(severity)
                             .setLabels(labels)
                             .build();
    }

    private record EventRow(Instant occurredAt, String description) {}
}
