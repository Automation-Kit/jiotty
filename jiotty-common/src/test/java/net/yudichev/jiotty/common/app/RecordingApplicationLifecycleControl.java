package net.yudichev.jiotty.common.app;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import static com.google.common.base.Preconditions.checkNotNull;

/// An [ApplicationLifecycleControl] that records each panic and checks its arguments as an [Application] does. Shutting down or restarting through it is
/// a test error.
public final class RecordingApplicationLifecycleControl implements ApplicationLifecycleControl {
    private final List<Panic> panics = new ArrayList<>();
    private final List<Panic> panicsView = Collections.unmodifiableList(panics);

    /// @return the panics in the order in which they arrived
    public List<Panic> panics() {
        return panicsView;
    }

    @Override
    public void initiateShutdown() {
        throw new UnsupportedOperationException();
    }

    @Override
    public void initiateRestart() {
        throw new UnsupportedOperationException();
    }

    @Override
    public boolean restarting() {
        return false;
    }

    @Override
    public void panic(String reason, Throwable cause) {
        panics.add(new Panic(reason, cause));
    }

    public record Panic(String reason, Throwable cause) {
        public Panic {
            checkNotNull(reason, "reason");
            checkNotNull(cause, "cause");
        }
    }
}
