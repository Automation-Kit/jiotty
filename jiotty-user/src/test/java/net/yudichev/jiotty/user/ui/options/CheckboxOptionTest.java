package net.yudichev.jiotty.user.ui.options;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.TaskExecutor;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class CheckboxOptionTest {
    private ProgrammableClock clock;
    private TestCheckboxOption option;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock();
        option = new TestCheckboxOption(clock.createSingleThreadedSchedulingExecutor("checkbox-option-test"),
                                        OptionMeta.<Boolean>builder()
                                                  .setTabName("Misc")
                                                  .setKey("test.checkbox")
                                                  .setLabel("Enabled")
                                                  .build());
    }

    @Test
    void submittedValueSetsTheCheckbox() {
        CompletableFuture<FormSubmitResult> result = option.onFormSubmit(Optional.of("true"));
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(FormSubmitResult.accepted(true));
        assertThat(option.isSet()).isTrue();
    }

    @Test
    void submissionWithNoValueIsRejectedAndLeavesTheCheckboxUnset() {
        CompletableFuture<FormSubmitResult> result = option.onFormSubmit(Optional.empty());
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(FormSubmitResult.rejected(OptionRejectionReasons.INVALID_VALUE));
        assertThat(option.isSet()).isFalse();
    }

    private static final class TestCheckboxOption extends CheckboxOption {
        TestCheckboxOption(TaskExecutor executor, OptionMeta<Boolean> meta) {
            super(executor, meta);
        }

        @Override
        public @Nullable Boolean onChanged() {
            return value();
        }
    }
}
