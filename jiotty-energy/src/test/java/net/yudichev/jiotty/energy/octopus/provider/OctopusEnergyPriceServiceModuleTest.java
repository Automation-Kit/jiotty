package net.yudichev.jiotty.energy.octopus.provider;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import io.micrometer.core.instrument.MeterRegistry;
import net.yudichev.jiotty.common.app.ApplicationLifecycleControl;
import net.yudichev.jiotty.common.async.ExecutorFactory;
import net.yudichev.jiotty.common.async.ListenerBackedTaskExceptionHandlerRegistry;
import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.TaskFailureReporter;
import net.yudichev.jiotty.common.inject.Bindings.Rng;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.metrics.NoopMeterRegistry;
import net.yudichev.jiotty.common.testutil.StartedLifecycleComponents;
import net.yudichev.jiotty.common.time.CurrentDateTimeProvider;
import net.yudichev.jiotty.connector.octopusenergy.AccountProperty;
import net.yudichev.jiotty.connector.octopusenergy.ElectricityMeter;
import net.yudichev.jiotty.connector.octopusenergy.ElectricityMeterPoint;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountData;
import net.yudichev.jiotty.connector.octopusenergy.OctopusAccountService;
import net.yudichev.jiotty.connector.octopusenergy.OctopusEnergy;
import net.yudichev.jiotty.connector.octopusenergy.Tariff;
import net.yudichev.jiotty.energy.octopus.EnergyProviderService;
import net.yudichev.jiotty.energy.octopus.OctopusTariffPriceServiceRegistry;
import net.yudichev.jiotty.energy.octopus.PriceForecastServiceRegistry;
import net.yudichev.jiotty.energy.octopus.TestPrices;
import net.yudichev.jiotty.timeseriescache.TimeSeriesCache;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.function.DoubleSupplier;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;

import static java.util.concurrent.CompletableFuture.completedFuture;
import static net.yudichev.jiotty.common.inject.BindingSpec.literally;
import static net.yudichev.jiotty.energy.octopus.provider.ProviderTestFixtures.createAgreement;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OctopusEnergyPriceServiceModuleTest {
    private static final Duration ACCOUNT_POLL_INTERVAL = Duration.ofHours(1);
    private static final String TARIFF = "E-1R-AGILE-23-12-06-A";

    private final StartedLifecycleComponents startedComponents = new StartedLifecycleComponents();
    private final ProgrammableClock clock = new ProgrammableClock();
    @Mock
    private OctopusEnergy octopusEnergy;
    @Mock
    private OctopusAccountService accountService;
    @Mock
    private OctopusTariffPriceServiceRegistry tariffRegistry;
    @Mock
    private PriceForecastServiceRegistry priceForecastRegistry;
    @Mock
    private TimeSeriesCache cache;
    @Mock
    private ApplicationLifecycleControl ownerLifecycleControl;

    /// Stubs [OctopusAccountService#getAccount()] with a future that never completes, so the poll of [AccountNodeImpl] delivers no account.
    @BeforeEach
    void setUp() {
        lenient().when(accountService.getAccount()).thenReturn(new CompletableFuture<>());
    }

    @AfterEach
    void tearDown() {
        startedComponents.close();
    }

    @Test
    void credentials_openTheAccountTheyName() {
        when(octopusEnergy.account("A-AAAAAAAA", "sk_test_xxxxxxxxxxxx")).thenReturn(accountService);

        startAndSubscribeToAuthState(builder()
                                             .setOctopusAccountId(literally("A-AAAAAAAA"))
                                             .setOctopusApiKey(literally("sk_test_xxxxxxxxxxxx"))
                                             .build());

        verify(accountService).subscribeToAuthState(any());
    }

    @Test
    void accountService_isUsedInsteadOfOpeningAnAccount() {
        startAndSubscribeToAuthState(builder()
                                             .setAccountService(literally(accountService))
                                             .build());

        verify(accountService).subscribeToAuthState(any());
        verifyNoInteractions(octopusEnergy);
    }

    @Test
    void accountPollInterval_setsHowOftenTheAccountIsFetched() {
        Duration interval = Duration.ofSeconds(5);
        when(accountService.getAccount()).thenReturn(completedFuture(OctopusAccountData.builder().build()));
        startAndSubscribeToAuthState(builder()
                                             .setAccountService(literally(accountService))
                                             .setAccountPollInterval(literally(interval))
                                             .build());
        clock.tick();

        clock.advanceTimeAndTick(interval.multipliedBy(2));

        verify(accountService, times(3)).getAccount();
    }

    @Test
    void build_refusesBothAccountSources() {
        OctopusEnergyPriceServiceModule.Builder builder = builder()
                .setOctopusAccountId(literally("A-AAAAAAAA"))
                .setOctopusApiKey(literally("sk_test_xxxxxxxxxxxx"))
                .setAccountService(literally(accountService));

        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void build_refusesOneCredentialBesideTheAccountService(boolean apiKey) {
        OctopusEnergyPriceServiceModule.Builder builder = withOneCredential(builder(), apiKey)
                .setAccountService(literally(accountService));

        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void build_refusesOneCredentialAlone(boolean apiKey) {
        OctopusEnergyPriceServiceModule.Builder builder = withOneCredential(builder(), apiKey);

        assertThatThrownBy(builder::build).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void build_refusesNoAccountSource() {
        assertThatThrownBy(() -> builder().build()).isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest(name = "{1}")
    @MethodSource
    void build_refusesAMissingRequiredSetting(UnaryOperator<OctopusEnergyPriceServiceModule.Builder> setTheOtherSetting, String expectedMessage) {
        OctopusEnergyPriceServiceModule.Builder builder =
                setTheOtherSetting.apply(OctopusEnergyPriceServiceModule.builder().setAccountService(literally(accountService)));

        assertThatThrownBy(builder::build).isInstanceOf(NullPointerException.class).hasMessage(expectedMessage);
    }

    static Stream<Arguments> build_refusesAMissingRequiredSetting() {
        return Stream.of(arguments(setting(builder -> builder.setAccountPollInterval(literally(ACCOUNT_POLL_INTERVAL))
                                                             .setOwnerLifecycleControl(literally(ApplicationLifecycleControl.NOOP))),
                                   "setForwardWindow was not called"),
                         arguments(setting(builder -> builder.setForwardWindow(literally(TestPrices.FORWARD_WINDOW))
                                                             .setOwnerLifecycleControl(literally(ApplicationLifecycleControl.NOOP))),
                                   "setAccountPollInterval was not called"),
                         arguments(setting(builder -> builder.setForwardWindow(literally(TestPrices.FORWARD_WINDOW))
                                                             .setAccountPollInterval(literally(ACCOUNT_POLL_INTERVAL))),
                                   "setOwnerLifecycleControl was not called"));
    }

    private static UnaryOperator<OctopusEnergyPriceServiceModule.Builder> setting(UnaryOperator<OctopusEnergyPriceServiceModule.Builder> setting) {
        return setting;
    }

    @Test
    void nonPositiveForwardWindow_failsTheStart() {
        ExposedKeyModule<EnergyProviderService> module = OctopusEnergyPriceServiceModule.builder()
                                                                                        .setAccountService(literally(accountService))
                                                                                        .setAccountPollInterval(literally(ACCOUNT_POLL_INTERVAL))
                                                                                        .setForwardWindow(literally(Duration.ZERO))
                                                                                        .setOwnerLifecycleControl(literally(ApplicationLifecycleControl.NOOP))
                                                                                        .build();

        assertThatThrownBy(() -> startAndSubscribeToAuthState(module)).hasRootCauseInstanceOf(IllegalArgumentException.class)
                                                                      .hasRootCauseMessage("forwardWindow must be positive: PT0S");
    }

    @Test
    void aPanicOfTheExposedService_panicsTheOwnerLifecycleControl() {
        var routingBug = new IllegalStateException("routing bug");
        when(tariffRegistry.forTariff(TARIFF)).thenThrow(routingBug);
        Tariff agreement = createAgreement(TARIFF, clock.currentInstant().minus(Duration.ofDays(1)), null);
        var meterPoint = ElectricityMeterPoint.builder()
                                              .setMpan("9999999999999")
                                              .addMeters(ElectricityMeter.builder().setSerialNumber("99XXX99999").build())
                                              .addTariffs(agreement)
                                              .build();
        OctopusAccountData account = OctopusAccountData.builder()
                                                       .addProperties(AccountProperty.builder().addElectricityMeterPoints(meterPoint).build())
                                                       .build();
        when(accountService.getAccount()).thenReturn(completedFuture(account));

        startAndSubscribeToAuthState(builder()
                                             .setAccountService(literally(accountService))
                                             .setOwnerLifecycleControl(literally(ownerLifecycleControl))
                                             .build());
        clock.tick();

        verify(ownerLifecycleControl).panic(anyString(), same(routingBug));
    }

    private static OctopusEnergyPriceServiceModule.Builder builder() {
        return OctopusEnergyPriceServiceModule.builder()
                                              .setForwardWindow(literally(TestPrices.FORWARD_WINDOW))
                                              .setAccountPollInterval(literally(ACCOUNT_POLL_INTERVAL))
                                              .setOwnerLifecycleControl(literally(ApplicationLifecycleControl.NOOP));
    }

    private static OctopusEnergyPriceServiceModule.Builder withOneCredential(OctopusEnergyPriceServiceModule.Builder builder, boolean apiKey) {
        return apiKey ? builder.setOctopusApiKey(literally("sk_test_xxxxxxxxxxxx")) : builder.setOctopusAccountId(literally("A-AAAAAAAA"));
    }

    private void startAndSubscribeToAuthState(ExposedKeyModule<EnergyProviderService> module) {
        Injector injector = Guice.createInjector(new AbstractModule() {
            @Override
            protected void configure() {
                bind(ExecutorFactory.class).toInstance(clock);
                bind(CurrentDateTimeProvider.class).toInstance(clock);
                bind(TaskFailureReporter.class).toInstance(new ListenerBackedTaskExceptionHandlerRegistry());
                bind(MeterRegistry.class).toInstance(new NoopMeterRegistry());
                bind(DoubleSupplier.class).annotatedWith(Rng.class).toInstance(() -> 0.5);
                bind(OctopusEnergy.class).toInstance(octopusEnergy);
                bind(OctopusTariffPriceServiceRegistry.class).toInstance(tariffRegistry);
                bind(PriceForecastServiceRegistry.class).toInstance(priceForecastRegistry);
                bind(TimeSeriesCache.class).toInstance(cache);
            }
        }, module);
        assertThat(startedComponents.startAll(injector)).isNotEmpty();
        injector.getInstance(module.getExposedKey()).subscribeToAuthState(_ -> {});
    }
}
