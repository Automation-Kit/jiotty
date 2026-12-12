package net.yudichev.jiotty.process;

/// A sink for the panic that stopped the process, which reports the panic where the process's operator reads it.
public interface PanicReporter {
    PanicReporter NONE = (_, _) -> {};

    /// @param reason why the application panicked
    /// @param cause  the failure with which the application panicked
    /// @implSpec runs on the thread that started the process, once the application has stopped and before logging shuts down. An implementation may block
    ///           and may log.
    void report(String reason, Throwable cause);
}
