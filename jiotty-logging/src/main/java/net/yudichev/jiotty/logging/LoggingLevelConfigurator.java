package net.yudichev.jiotty.logging;

import java.util.Map;

public interface LoggingLevelConfigurator {
    void setLoggingLevel(String loggerName, String logLevel);

    void setLoggingLevels(Map<String, String> levelsByLoggerName);

    void resetLoggingLevel(String loggerName);

    /// @return a map with one entry per logger whose level was set via this service and has not been reset since:
    /// - the key is the logger's name;
    /// - the value is the name of the logger's level, such as `DEBUG`.
    Map<String, String> getLevelsByLoggerName();
}
