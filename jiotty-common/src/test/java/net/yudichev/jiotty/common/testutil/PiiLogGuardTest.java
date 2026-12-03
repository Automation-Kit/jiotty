package net.yudichev.jiotty.common.testutil;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static net.yudichev.jiotty.common.testutil.PiiLogGuard.EMAIL_ADDRESS;
import static net.yudichev.jiotty.common.testutil.PiiLogGuard.PRECISE_COORDINATE;
import static net.yudichev.jiotty.common.testutil.PiiLogGuard.VIN;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/// Every test's `afterEach` drains the violations that [PiiLogGuard] records, so these tests run alone: a concurrent test would drain the ones planted here,
/// and fail on them.
@Isolated
class PiiLogGuardTest {
    private static final Logger logger = LogManager.getLogger(PiiLogGuardTest.class);

    @BeforeAll
    static void installGuard() {
        // The Extension registration is a consumer's to supply (see PiiLogGuardInstaller), so the end-to-end cases below install the guard themselves.
        new PiiLogGuardInstaller(List.of("net.yudichev")).install();
    }

    @ParameterizedTest
    @MethodSource
    void scanNamesTheKindOfPersonalDataFound(String text, String category) {
        assertThat(PiiLogGuard.scan(text)).hasValue(category);
    }

    static Stream<Arguments> scanNamesTheKindOfPersonalDataFound() {
        return Stream.of(arguments("signed in as alex.smith@example.co.uk", EMAIL_ADDRESS),
                         arguments("recipients=[a@b.io]", EMAIL_ADDRESS),
                         arguments("car VIN 5YJ3E1EA1JF000001 reported", VIN),
                         arguments("VIN:5YJ3E1EA1JF000001", VIN),
                         arguments("5YJ3E1EA1JF000001", VIN),
                         arguments("LatLon[lat=51.501234, lon=-0.142567]", PRECISE_COORDINATE),
                         arguments("{\"lat\": 51.501234}", PRECISE_COORDINATE),
                         arguments("LAT: 51.5073", PRECISE_COORDINATE),
                         arguments("longitude=-0.142567", PRECISE_COORDINATE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"UserProfile[id=u016, email=ale…, displayName=Ale…, timezone=Europe/London]",
            "arrived at ~{51.5,-0.1}",
            "CarChargeRecordable[carId=VIN:5YJ…, soc=72.5]",
            "TRANSACTIONFAILED after 3 attempts",
            "ratedCostCcyPerkW=0.00833333333333333",
            "available SoC boost 4.1544036666607553E-4% is too low",
            "latency 12.345678 ms",
            "mentioned @example.com",
            "token 5YJ3E1EA1JF0000012",
            "token X5YJ3E1EA1JF000001",
            "code ABCDEFGHJKLMNPRST",
            "count 12345678901234567",
            "code 1234567890123456A",
            "code 5YJ3E1EA1JF00000I",
            "code 5yj3e1ea1jf000001",
            "flat=51.501234"})
    void scanPassesRedactedAndInnocentText(String text) {
        assertThat(PiiLogGuard.scan(text)).isEmpty();
    }

    /// A state dump logged at DEBUG can hold a word tens of thousands of characters long, and the guard scans every line that the tests log.
    @Test
    void scanTakesTimeLinearInTheLengthOfAWord() {
        String longWord = "a".repeat(200_000);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> assertThat(PiiLogGuard.scan(longWord)).isEmpty());
    }

    /// Exercises the guard as a build runs it: through an ordinary logger, at a level the installer had to raise for the line to render at all.
    @Test
    void recordsPersonalDataAnOrdinaryLogLineCarries() {
        logger.debug("home is at lat={}", 51.501234);

        assertThat(PiiLogGuard.drainViolations()).anySatisfy(violation -> assertThat(violation)
                .contains(PRECISE_COORDINATE)
                .contains(PiiLogGuardTest.class.getName())
                .contains("home is at lat={}")
                .doesNotContain("51.501234"));
    }

    @Test
    void recordsPersonalDataAnExceptionMessageCarries() {
        logger.debug("lookup failed", new IllegalStateException("no route for alex.smith@example.co.uk"));

        assertThat(PiiLogGuard.drainViolations()).anySatisfy(violation -> assertThat(violation)
                .contains(EMAIL_ADDRESS)
                .doesNotContain("alex.smith"));
    }
}
