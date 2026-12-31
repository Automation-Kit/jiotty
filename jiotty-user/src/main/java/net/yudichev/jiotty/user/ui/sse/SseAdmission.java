package net.yudichev.jiotty.user.ui.sse;

/// A budget of concurrent streams, shared by everything that draws on it. Safe to call from any thread.
public interface SseAdmission {
    /// A budget that admits every stream and records nothing.
    static SseAdmission unlimited() {
        return UnlimitedSseAdmission.INSTANCE;
    }

    /// Takes a slot for one more stream, or refuses when the budget is spent.
    ///
    /// @return `true` if the stream may open, in which case the caller must call [#release()] once the stream has ended
    boolean tryAdmit();

    /// Gives back the slot one stream held.
    void release();

    /// Records a stream a channel refused because the channel itself was full.
    void recordChannelFull();

    /// Records a stream dropped because its client fell too far behind in reading.
    void recordSlowReaderDropped();
}
