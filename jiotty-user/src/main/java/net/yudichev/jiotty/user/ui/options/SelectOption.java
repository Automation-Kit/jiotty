package net.yudichev.jiotty.user.ui.options;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Enums;
import com.google.common.collect.ImmutableList;
import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.common.async.TaskExecutor;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static java.util.concurrent.CompletableFuture.completedFuture;

/// An option whose value is one constant of `E`. Its DTO names each choice, and the current value, by the constant's [Enum#name()]. The DTO carries no
/// wording for a choice. A submission names the chosen constant the same way.
///
/// @param <E> the enum whose constants are the choices
public abstract class SelectOption<E extends Enum<E>> extends BaseOption<E> {
    /// The [StandardOptionDtos.Select#type()] of every [SelectOption]'s DTO.
    @VisibleForTesting
    static final String TYPE = "select";

    private final Class<E> enumClass;
    private final ImmutableList<String> choiceIds;

    protected SelectOption(TaskExecutor executor, OptionMeta<E> meta, Class<E> enumClass) {
        super(executor, meta, TypeToken.of(enumClass));
        this.enumClass = enumClass;
        E[] choices = enumClass.getEnumConstants();
        var builder = ImmutableList.<String>builderWithExpectedSize(choices.length);
        for (E choice : choices) {
            builder.add(choice.name());
        }
        choiceIds = builder.build();
    }

    @Override
    public final CompletableFuture<FormSubmitResult> onFormSubmit(Optional<String> value) {
        return value.flatMap(id -> Enums.getIfPresent(enumClass, id).toJavaUtil())
                    .map(choice -> submit(choice, Enum::name))
                    .orElseGet(() -> completedFuture(INVALID_VALUE_REJECTION));
    }

    @Override
    public OptionDto toDtoUnsafe() {
        return new StandardOptionDtos.Select(TYPE,
                                             meta().key(),
                                             meta().label(),
                                             meta().tabName(),
                                             getFormOrder(),
                                             meta().tags(),
                                             choiceIds,
                                             getValue().map(Enum::name).orElse(null));
    }
}
