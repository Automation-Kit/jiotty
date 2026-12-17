package net.yudichev.jiotty.user.ui.options;

import com.google.common.reflect.TypeToken;
import net.yudichev.jiotty.common.async.TaskExecutor;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.Closeable;
import net.yudichev.jiotty.common.lang.Json;
import net.yudichev.jiotty.common.lang.StringFormattable;
import net.yudichev.jiotty.common.observer.Listeners;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.concurrent.CompletableFuture.completedFuture;

public abstract class BaseOption<T> implements Option<T>, StringFormattable {
    /// A rejection that names only [OptionRejectionReasons#INVALID_VALUE]. It carries nothing of the submitted value.
    protected static final FormSubmitResult INVALID_VALUE_REJECTION = FormSubmitResult.rejected(OptionRejectionReasons.INVALID_VALUE);

    private final TaskExecutor executor;
    private final OptionMeta<T> meta;
    private final TypeToken<T> valueType;
    private final Listeners<Option<T>> changeListeners = new Listeners<>();
    private @Nullable T value;

    /// Resolves [#getValueType()] from the subclass's binding of `T`. The concrete subclass must bind `T`.
    protected BaseOption(TaskExecutor executor, OptionMeta<T> meta) {
        this.executor = checkNotNull(executor);
        this.meta = checkNotNull(meta);
        valueType = new TypeToken<>(getClass()) {};
    }

    /// Takes [#getValueType()] from `valueType`. A subclass that leaves `T` unbound, such as a subclass created inside a generic class, must use this
    /// constructor.
    ///
    /// @param valueType the type of this option's value, which [#getValueType()] returns
    protected BaseOption(TaskExecutor executor, OptionMeta<T> meta, TypeToken<T> valueType) {
        this.executor = checkNotNull(executor);
        this.meta = checkNotNull(meta);
        this.valueType = checkNotNull(valueType);
    }

    @Override
    public OptionMeta<T> meta() {
        return meta;
    }

    @Override
    public final TypeToken<T> getValueType() {
        return valueType;
    }

    @Override
    public final int getFormOrder() {
        return meta().formOrder();
    }

    @Override
    public CompletableFuture<OptionDto> toDto() {
        return executor.submit(this::toDtoUnsafe);
    }

    @Override
    public final @Nullable T value() {
        return value;
    }

    @Override
    public Closeable addChangeListener(Consumer<Option<T>> listener) {
        return changeListeners.addListener(executor, () -> Optional.of(this), listener);
    }

    @Override
    public final CompletableFuture<T> setValue(T value) {
        return executor.submit(() -> setValueSync(value));
    }

    /// Why this option refuses `value`, or empty when it accepts it. Overriding it states the rule once: a form submission answers with the refusal, and
    /// [#setValueSync(T)] throws it.
    ///
    /// @param value the submitted value, `null` where the form cleared the option
    protected Optional<OptionRejection> validate(@Nullable T value) {
        return Optional.empty();
    }

    /// Applies a value submitted from a form, answering with the saved value as the client displays it.
    protected final CompletableFuture<FormSubmitResult> submit(T value) {
        return submit(value, saved -> saved);
    }

    /// Applies a value submitted from a form, answering with `responseMapper` applied to the saved value.
    ///
    /// @param responseMapper renders the saved value for the client; may answer `null` where the option holds nothing
    protected final CompletableFuture<FormSubmitResult> submit(T value, Function<T, @Nullable Object> responseMapper) {
        return submit(() -> value, responseMapper);
    }

    /// Applies a value submitted as a JSON body that is already this option's own value.
    ///
    /// @param type what the body is expected to hold
    protected final CompletableFuture<FormSubmitResult> submitJson(Optional<String> body, Class<? extends T> type) {
        return submitJson(body, type, value -> value);
    }

    /// Applies a value submitted as a JSON body. A body that is absent or will not parse is refused, and is not reported as a failure, because a client that
    /// sends the wrong shape is not a fault of ours. The body is whatever the form held, so the refusal quotes nothing of the body.
    ///
    /// @param type        what the body is expected to hold
    /// @param valueMapper turns that into this option's own value, on this option's executor
    protected final <B> CompletableFuture<FormSubmitResult> submitJson(Optional<String> body, Class<B> type, Function<B, T> valueMapper) {
        return submitJson(body, type, valueMapper, saved -> saved);
    }

    /// Applies a value submitted as a JSON body and responds with the result of `responseMapper` applied to the saved value. An absent or unparseable body is
    /// rejected in the same way as by [#submitJson(Optional, Class, Function)].
    ///
    /// @param responseMapper converts the saved value into the response, and runs on this option's executor. It may return `null` when the option has no
    ///                       value, and an exception it throws fails the submission.
    protected final <B> CompletableFuture<FormSubmitResult> submitJson(Optional<String> body,
                                                                       Class<B> type,
                                                                       Function<B, T> valueMapper,
                                                                       Function<T, @Nullable Object> responseMapper) {
        return submitParsed(body, type, parsed -> submit(() -> valueMapper.apply(parsed), responseMapper));
    }

    /// Applies a value submitted as a JSON body as [#submitJson(Optional, Class, Function, Function)] does. The returned future completes once the future
    /// that `responseMapper` returns completes: with an accepted [FormSubmitResult] holding that future's result, or exceptionally with that future's
    /// failure. Use this method where storing a value does not apply the value at once, and the returned future must report whether the value was applied.
    ///
    /// @param <B>            the type that the JSON body is parsed into
    /// @param responseMapper converts the saved value into a future of the response, on this option's executor. The future may complete with `null` when
    ///                       the option has no value. An exception that `responseMapper` throws fails the submission.
    protected final <B> CompletableFuture<FormSubmitResult> submitJsonAwaiting(Optional<String> body,
                                                                               Class<B> type,
                                                                               Function<B, T> valueMapper,
                                                                               Function<T, ? extends CompletableFuture<?>> responseMapper) {
        return submitParsed(body, type, parsed -> executor.submit(() -> {
            T value = valueMapper.apply(parsed);
            return validate(value)
                    .map(rejection -> completedFuture(FormSubmitResult.rejected(rejection)))
                    .orElseGet(() -> responseMapper.apply(store(value)).thenApply(FormSubmitResult::accepted));
        }).thenCompose(Function.identity()));
    }

    /// Parses `body` as `type` and applies `submission` to the parsed value.
    ///
    /// @param <B> the type that the JSON body is parsed into
    /// @return the future that `submission` returns, or a future completed with [#INVALID_VALUE_REJECTION] when `body` is absent or does not parse as `type`
    private static <B> CompletableFuture<FormSubmitResult> submitParsed(Optional<String> body,
                                                                        Class<B> type,
                                                                        Function<B, CompletableFuture<FormSubmitResult>> submission) {
        return body.flatMap(encoded -> Json.tryParse(encoded, type))
                   .map(submission)
                   .orElseGet(() -> completedFuture(INVALID_VALUE_REJECTION));
    }

    /// Validates and stores the value `valueSupplier` produces, all in one task on this option's executor — so a value derived from the one already stored
    /// reads it and writes its successor in the same turn. Use this overload wherever the submitted value is built from [#value()].
    ///
    /// @param valueSupplier  produces the value to store, on this option's executor
    /// @param responseMapper renders the saved value for the client; may answer `null` where the option holds nothing
    protected final CompletableFuture<FormSubmitResult> submit(Supplier<? extends T> valueSupplier, Function<T, @Nullable Object> responseMapper) {
        return executor.submit(() -> {
            T value = valueSupplier.get();
            return validate(value)
                    .map(FormSubmitResult::rejected)
                    .orElseGet(() -> FormSubmitResult.accepted(responseMapper.apply(store(value))));
        });
    }

    @Override
    public void applyDefault() {
        setValueSync(meta.defaultValue().orElse(null));
    }

    /// Applies a value [#validate(T)] has accepted, returning the enriched form to store.
    ///
    /// @return the value to hold, `null` where the option holds nothing
    public abstract @Nullable T onChanged();

    @Override
    public String toString() {
        return toString(32);
    }

    @Override
    public void formatTo(Appendable appendable) {
        Append.to(appendable, meta.key());
        Append.to(appendable, '=');
        Append.to(appendable, value);
    }

    @Override
    public T setValueSync(T value) {
        validate(value).ifPresent(rejection -> {
            throw rejection.toException();
        });
        return store(value);
    }

    /// Sets the value and notifies the change listeners, skipping [#validate(T)] and [#onChanged()]. Use it, on this option's executor, for a value the
    /// option's owner has already applied.
    protected final void setValueWithoutApplying(T value) {
        if (!Objects.equals(this.value, value)) {
            this.value = value;
            changeListeners.notify(this);
        }
    }

    /// Notifies the change listeners with this option's current value, for a change to what [#toDtoUnsafe()] renders besides the value. Call this method
    /// on this option's executor.
    protected final void notifyDtoChanged() {
        changeListeners.notify(this);
    }

    /// Stores a value [#validate(T)] has already accepted, enriching it through [#onChanged()] and putting the previous value back if that fails.
    ///
    /// @return the value as submitted, which is what a caller asked to store — [#value()] holds the enriched one
    private T store(T value) {
        if (!Objects.equals(this.value, value)) {
            T oldValue = this.value;
            this.value = value;
            try {
                this.value = onChanged();
            } catch (RuntimeException e) {
                this.value = oldValue;
                throw e;
            }
            changeListeners.notify(this);
        }
        return value;
    }
}
