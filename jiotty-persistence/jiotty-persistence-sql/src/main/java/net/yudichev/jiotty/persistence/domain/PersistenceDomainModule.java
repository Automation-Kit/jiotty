package net.yudichev.jiotty.persistence.domain;

import com.google.inject.BindingAnnotation;
import net.yudichev.jiotty.common.async.SchedulingExecutor;
import net.yudichev.jiotty.common.inject.BaseExposedKeyModule;
import net.yudichev.jiotty.common.inject.BaseModuleBuilder;
import net.yudichev.jiotty.common.inject.BindingSpec;
import net.yudichev.jiotty.common.inject.ExposedKeyModule;
import net.yudichev.jiotty.common.inject.SpecifiedAnnotation;
import net.yudichev.jiotty.persistence.db.DataSourceFactory;

import java.lang.annotation.Retention;
import java.lang.annotation.Target;

import static com.google.common.base.Preconditions.checkNotNull;
import static java.lang.annotation.ElementType.FIELD;
import static java.lang.annotation.ElementType.METHOD;
import static java.lang.annotation.ElementType.PARAMETER;
import static java.lang.annotation.RetentionPolicy.RUNTIME;

public final class PersistenceDomainModule extends BaseExposedKeyModule<PersistenceDomainService> {
    private final BindingSpec<DataSourceFactory> dataSourceFactorySpec;
    private final BindingSpec<SchedulingExecutor> executorSpec;
    private final BindingSpec<String> poolNameSpec;

    private PersistenceDomainModule(BindingSpec<DataSourceFactory> dataSourceFactorySpec,
                                    BindingSpec<SchedulingExecutor> executorSpec,
                                    BindingSpec<String> poolNameSpec,
                                    SpecifiedAnnotation specifiedAnnotation) {
        super(specifiedAnnotation);
        this.dataSourceFactorySpec = checkNotNull(dataSourceFactorySpec);
        this.executorSpec = checkNotNull(executorSpec);
        this.poolNameSpec = checkNotNull(poolNameSpec);
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    protected void configure() {
        dataSourceFactorySpec.bind(DataSourceFactory.class)
                             .annotatedWith(Dependency.class)
                             .installedBy(this::installLifecycleComponentModule);
        executorSpec.bind(SchedulingExecutor.class)
                    .annotatedWith(Dependency.class)
                    .installedBy(this::installLifecycleComponentModule);
        poolNameSpec.bind(String.class)
                    .annotatedWith(PoolName.class)
                    .installedBy(this::installLifecycleComponentModule);
        bind(exposedKey).to(registerLifecycleComponent(PersistenceDomainServiceImpl.class));
        expose(exposedKey);
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface Dependency {
    }

    @BindingAnnotation
    @Target({FIELD, PARAMETER, METHOD})
    @Retention(RUNTIME)
    @interface PoolName {
    }

    public static final class Builder extends BaseModuleBuilder<PersistenceDomainService, Builder> {
        private BindingSpec<DataSourceFactory> dataSourceFactorySpec;
        private BindingSpec<SchedulingExecutor> executorSpec;
        private BindingSpec<String> poolNameSpec;

        public Builder setDataSourceFactory(BindingSpec<DataSourceFactory> dataSourceFactorySpec) {
            this.dataSourceFactorySpec = checkNotNull(dataSourceFactorySpec);
            return this;
        }

        /// Sets the executor on which the service runs every schema step. Where a component uses a handle from
        /// [PersistenceDomainService#ensureDomainReady(PersistenceDomainConfig, PersistenceDomainService.ReadyStep)], pass the executor on which that
        /// component runs its database tasks: that handle's [PersistenceDomainHandle#getConnection()] must be called on the executor set here.
        public Builder setExecutor(BindingSpec<SchedulingExecutor> executorSpec) {
            this.executorSpec = checkNotNull(executorSpec);
            return this;
        }

        /// Names the module's one connection pool. The name becomes the `pool` tag on the pool's HikariCP metrics.
        public Builder setPoolName(BindingSpec<String> poolNameSpec) {
            this.poolNameSpec = checkNotNull(poolNameSpec);
            return this;
        }

        @Override
        public ExposedKeyModule<PersistenceDomainService> build() {
            return new PersistenceDomainModule(dataSourceFactorySpec, executorSpec, poolNameSpec, specifiedAnnotation());
        }
    }
}
