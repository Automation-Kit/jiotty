package net.yudichev.jiotty.common.async;

import java.util.function.BiConsumer;

/// Reporting half of [TaskExceptionHandlerRegistry], for components that guard their own work or otherwise want to report unexpected failures to the host
/// application's registered [handler][TaskExceptionHandlerRegistry#addExceptionHandler(BiConsumer)].
public interface TaskFailureReporter {
    /// @param taskDescription names the work in the failure report an operator reads, in the words of what was being done
    /// @implSpec **Never throws.** Reporting sites call this method from catch blocks that go on to rethrow the reported failure or to complete a request.
    ///           An implementation must therefore contain and log a failure of the registered handler, so the failure that prompted the report stays
    ///           intact.
    void onTaskException(String taskDescription, Throwable exception);
}
