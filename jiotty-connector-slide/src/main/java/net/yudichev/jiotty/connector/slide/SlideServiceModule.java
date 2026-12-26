package net.yudichev.jiotty.connector.slide;

import com.google.inject.BindingAnnotation;
import com.google.inject.Key;
import net.yudichev.jiotty.common.inject.BaseExposedKeyModule;
import net.yudichev.jiotty.common.inject.BaseModuleBuilder;
import net.yudichev.jiotty.common.inject.BindingSpec;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.SpecifiedAnnotation;
import org.jspecify.annotations.Nullable;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;
import java.util.Optional;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static net.yudichev.jiotty.common.inject.BindingSpec.literally;

public final class SlideServiceModule extends BaseExposedKeyModule<SlideService> {
    private final BindingSpec<String> hostSpec;
    private final BindingSpec<String> deviceCodeSpec;
    private final Optional<BindingSpec<Double>> positionVerificationToleranceSpec;

    private SlideServiceModule(BindingSpec<String> hostSpec,
                               BindingSpec<String> deviceCodeSpec,
                               Optional<BindingSpec<Double>> positionVerificationToleranceSpec,
                               SpecifiedAnnotation specifiedAnnotation) {
        super(specifiedAnnotation);
        this.hostSpec = checkNotNull(hostSpec, "setLocalConnection is required");
        this.deviceCodeSpec = checkNotNull(deviceCodeSpec, "setLocalConnection is required");
        this.positionVerificationToleranceSpec = checkNotNull(positionVerificationToleranceSpec);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected void configure() {
        hostSpec.bind(String.class)
                .annotatedWith(DeviceHost.class)
                .installedBy(this::installLifecycleComponentModule);
        deviceCodeSpec.bind(String.class)
                      .annotatedWith(LocalSlideService.DeviceCode.class)
                      .installedBy(this::installLifecycleComponentModule);
        Key<LocalSlideService> localServiceKey = registerLifecycleComponent(LocalSlideService.class);

        positionVerificationToleranceSpec.ifPresentOrElse(
                toleranceSpec -> {
                    toleranceSpec.bind(Double.class)
                                 .annotatedWith(VerifyingSlideService.Tolerance.class)
                                 .installedBy(this::installLifecycleComponentModule);
                    bind(SlideService.class).annotatedWith(VerifyingSlideService.Delegate.class).to(localServiceKey);
                    bind(exposedKey).to(registerLifecycleComponent(VerifyingSlideService.class));
                },
                () -> bind(exposedKey).to(localServiceKey));
        expose(exposedKey);
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface DeviceHost {
    }

    public static final class Builder extends BaseModuleBuilder<SlideService, Builder> {
        private @Nullable BindingSpec<String> hostSpec;
        private @Nullable BindingSpec<String> deviceCodeSpec;
        private @Nullable BindingSpec<Double> positionVerificationToleranceSpec;

        public Builder setLocalConnection(BindingSpec<String> hostSpec, BindingSpec<String> deviceCodeSpec) {
            this.hostSpec = checkNotNull(hostSpec);
            this.deviceCodeSpec = checkNotNull(deviceCodeSpec);
            return this;
        }

        public Builder withPositionVerification() {
            return withPositionVerification(literally(0.11));
        }

        public Builder withPositionVerification(BindingSpec<Double> positionVerificationToleranceSpec) {
            this.positionVerificationToleranceSpec = checkNotNull(positionVerificationToleranceSpec);
            return this;
        }

        @Override
        public ExposedKeyModule<SlideService> build() {
            return new SlideServiceModule(hostSpec,
                                          deviceCodeSpec,
                                          Optional.ofNullable(positionVerificationToleranceSpec),
                                          specifiedAnnotation());
        }
    }
}
