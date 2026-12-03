package net.yudichev.jiotty.common.testutil;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.parallel.Isolated;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static net.yudichev.jiotty.common.testutil.PiiLogGuard.EMAIL_ADDRESS;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// Every test's `afterEach` drains the violations that [PiiLogGuard] records, so these tests run alone: a concurrent test would drain the ones planted here,
/// and fail on them. Replacing log4j's configuration also discards the logger configurations of a concurrent [LogCapture].
@Isolated
@ExtendWith(MockitoExtension.class)
class PiiLogGuardInstallerTest {
    private static final Logger logger = LogManager.getLogger(PiiLogGuardInstallerTest.class);

    private PiiLogGuardInstaller installer;

    @BeforeEach
    void setUp() {
        installer = new PiiLogGuardInstaller(List.of("net.yudichev"));
        installer.install();
        PiiLogGuard.drainViolations();
    }

    @Test
    void failsTheTestThatDrainsAViolation(@Mock ExtensionContext context) {
        logger.debug("registered {}", "alex.smith@example.co.uk");

        assertThatThrownBy(() -> installer.afterEach(context))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(EMAIL_ADDRESS)
                .hasMessageContaining(PiiLogGuardInstallerTest.class.getName())
                .hasMessageContaining("registered {}");
    }

    @Test
    void passesWhenTheLogsAreClean(@Mock ExtensionContext context) {
        logger.debug("signed in as {}", "u016");

        assertThatCode(() -> installer.afterEach(context)).doesNotThrowAnyException();
    }

    @Test
    void reportsEachViolationOnce(@Mock ExtensionContext context) {
        logger.debug("invited {}", "alex.smith@example.co.uk");
        assertThatThrownBy(() -> installer.afterEach(context)).isInstanceOf(AssertionError.class);

        assertThatCode(() -> installer.afterEach(context)).doesNotThrowAnyException();
    }

    /// log4j replaces its configuration as it starts, which is when the first `beforeAll` of a run with concurrent classes installs the guard.
    @Test
    void guardsTheConfigurationThatReplacesTheGuardedOne(@Mock ExtensionContext context) {
        ((LoggerContext) LogManager.getContext(false)).reconfigure();

        logger.debug("moved to {}", "alex.smith@example.co.uk");

        assertThatThrownBy(() -> installer.afterEach(context))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining(EMAIL_ADDRESS)
                .hasMessageContaining("moved to {}");
    }
}
