package net.yudichev.jiotty.user.ui.options;

import net.yudichev.jiotty.common.async.ProgrammableClock;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.async.TaskExecutor;
import net.yudichev.jiotty.persistence.varstore.InMemoryVarStore;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;

class SelectOptionTest {
    private static final String OPTION_KEY = "test.select";
    private static final String TAG = "test-group";

    private ProgrammableClock clock;
    private SchedulingExecutor executor;
    private TestSelectOption option;

    @BeforeEach
    void setUp() {
        clock = new ProgrammableClock();
        executor = clock.createSingleThreadedSchedulingExecutor("select-option-test");
        option = new TestSelectOption(executor, createMeta(Mode.SLOW));
        option.setValueSync(Mode.SLOW);
    }

    @Test
    void submittedIdIsStoredAsItsConstantAndAnsweredWithItsName() {
        CompletableFuture<FormSubmitResult> result = option.onFormSubmit(Optional.of("FAST"));
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(FormSubmitResult.accepted("FAST"));
        assertThat(option.getValue()).contains(Mode.FAST);
    }

    /// @param id the submitted choice id; `null` stands for a submission that carries no value
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"fast", "Fast", "MEDIUM", ""})
    void submissionNamingNoConstantIsRejectedAndKeepsTheValue(@Nullable String id) {
        CompletableFuture<FormSubmitResult> result = option.onFormSubmit(Optional.ofNullable(id));
        clock.tick();

        assertThat(result).succeedsWithin(Duration.ZERO).isEqualTo(FormSubmitResult.rejected(OptionRejectionReasons.INVALID_VALUE));
        assertThat(option.getValue()).contains(Mode.SLOW);
    }

    @Test
    void dtoListsChoiceNamesInDeclarationOrderWithTheValueName() {
        assertThat(option.toDtoUnsafe()).isEqualTo(new StandardOptionDtos.Select(SelectOption.TYPE,
                                                                                 OPTION_KEY,
                                                                                 "Mode",
                                                                                 "Misc",
                                                                                 Option.DEFAULT_FORM_ORDER,
                                                                                 Set.of(TAG),
                                                                                 List.of("SLOW", "FAST"),
                                                                                 "SLOW"));
    }

    @Test
    void dtoOfAnOptionWithNoValueCarriesNoValue() {
        var optionWithNoValue = new TestSelectOption(executor, createMeta(Mode.SLOW));

        assertThat(optionWithNoValue.toDtoUnsafe()).isEqualTo(new StandardOptionDtos.Select(SelectOption.TYPE,
                                                                                            OPTION_KEY,
                                                                                            "Mode",
                                                                                            "Misc",
                                                                                            Option.DEFAULT_FORM_ORDER,
                                                                                            Set.of(TAG),
                                                                                            List.of("SLOW", "FAST"),
                                                                                            null));
    }

    @Test
    void optionCreatedInsideGenericClassPersistsAndLoadsItsValue() {
        var persistence = new OptionPersistenceImpl(new InMemoryVarStore());
        SelectOption<Mode> savedOption = new GenericSelectFactory<>(Mode.class).create(executor, createMeta(Mode.SLOW));
        savedOption.setValueSync(Mode.FAST);
        persistence.save(savedOption);

        SelectOption<Mode> loadedOption = new GenericSelectFactory<>(Mode.class).create(executor, createMeta(Mode.SLOW));
        persistence.load(loadedOption);

        assertThat(loadedOption.getValueType().getRawType()).isEqualTo(Mode.class);
        assertThat(loadedOption.getValue()).contains(Mode.FAST);
    }

    private static OptionMeta<Mode> createMeta(Mode defaultValue) {
        return OptionMeta.<Mode>builder()
                         .setTabName("Misc")
                         .setKey(OPTION_KEY)
                         .setLabel("Mode")
                         .setDefaultValue(defaultValue)
                         .addTags(TAG)
                         .build();
    }

    private enum Mode {SLOW, FAST}

    private static final class TestSelectOption extends SelectOption<Mode> {
        TestSelectOption(TaskExecutor executor, OptionMeta<Mode> meta) {
            super(executor, meta, Mode.class);
        }

        @Override
        public @Nullable Mode onChanged() {
            return value();
        }
    }

    /// A factory that creates each [SelectOption] inside this generic record. The anonymous subclass of each created option therefore leaves `E` unbound.
    ///
    /// @param <E> the enum whose constants are the created options' choices
    private record GenericSelectFactory<E extends Enum<E>>(Class<E> enumClass) {
        SelectOption<E> create(TaskExecutor executor, OptionMeta<E> meta) {
            return new SelectOption<>(executor, meta, enumClass) {
                @Override
                public @Nullable E onChanged() {
                    return value();
                }
            };
        }
    }
}
