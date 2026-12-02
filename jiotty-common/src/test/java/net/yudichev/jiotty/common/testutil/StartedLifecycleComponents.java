package net.yudichev.jiotty.common.testutil;

import com.google.inject.Binding;
import com.google.inject.Injector;
import com.google.inject.TypeLiteral;
import net.yudichev.jiotty.common.inject.LifecycleComponent;
import net.yudichev.jiotty.common.lang.BaseIdempotentCloseable;

import java.util.ArrayList;
import java.util.List;

/// A test fixture holding the [LifecycleComponent]s that it has started, each in the order of its injector's bindings, as an application starts them.
/// [#close()] stops them in the reverse order.
public final class StartedLifecycleComponents extends BaseIdempotentCloseable {
    private final List<LifecycleComponent> components = new ArrayList<>();

    /// Starts every [LifecycleComponent] bound in `injector`, in binding order. A component that fails to start leaves the components started before it
    /// running, and [#close()] stops them.
    ///
    /// @return the bindings of the components started
    public List<Binding<LifecycleComponent>> startAll(Injector injector) {
        List<Binding<LifecycleComponent>> bindings = injector.findBindingsByType(new TypeLiteral<>() {});
        for (Binding<LifecycleComponent> binding : bindings) {
            LifecycleComponent component = binding.getProvider().get();
            component.start();
            components.add(component);
        }
        return bindings;
    }

    @Override
    protected void doClose() {
        components.reversed().forEach(LifecycleComponent::stop);
    }
}
