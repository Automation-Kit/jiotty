package net.yudichev.jiotty.persistence.test;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;

// FirstClass and SecondClass stand in for two test classes; EmbeddedPostgresExtension tells them apart by the Class that getRequiredTestClass() returns
@SuppressWarnings("EmptyClass")
@ExtendWith(MockitoExtension.class)
class EmbeddedPostgresExtensionTest {
    private final EmbeddedPostgresExtension extension = new EmbeddedPostgresExtension();

    @Mock
    private ExtensionContext firstClassContext;
    @Mock
    private ExtensionContext secondClassContext;

    @BeforeEach
    void setUp() {
        doReturn(FirstClass.class).when(firstClassContext).getRequiredTestClass();
        doReturn(SecondClass.class).when(secondClassContext).getRequiredTestClass();
        asUnchecked(() -> extension.beforeAll(firstClassContext));
    }

    @AfterEach
    void tearDown() {
        extension.afterAll(secondClassContext);
        extension.afterAll(firstClassContext);
    }

    /// JUnit runs [EmbeddedPostgresExtension#afterAll] for a class whose [EmbeddedPostgresExtension#beforeAll] failed, so the refused class's
    /// [EmbeddedPostgresExtension#afterAll] is part of the sequence under test.
    @Test
    void startingForASecondClassWhileTheFirstRunsFailsNamingTheSecondAndLeavesTheFirstRunning() {
        assertThatThrownBy(() -> extension.beforeAll(secondClassContext))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(SecondClass.class.getName());
        extension.afterAll(secondClassContext);

        assertThat(extension.tableExists("absent")).as("the first class's Postgres still serves queries").isFalse();
    }

    @Test
    void startsForTheNextClassOnceTheFirstHasFinished() {
        extension.afterAll(firstClassContext);

        asUnchecked(() -> extension.beforeAll(secondClassContext));

        assertThat(extension.tableExists("absent")).isFalse();
    }

    private static final class FirstClass {}

    private static final class SecondClass {}
}
