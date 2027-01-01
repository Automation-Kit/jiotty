package net.yudichev.jiotty.connector.expopush;

import com.fasterxml.jackson.annotation.JsonProperty;

/// The prominence with which iOS presents a notification.
public enum ExpoPushInterruptionLevel {
    /// Lights up the screen and can play a sound. iOS presents an ordinary notification at this level.
    @JsonProperty("active")
    ACTIVE,
    /// Plays a sound even on a muted device. Requires the critical alerts entitlement, which Apple grants on request.
    @JsonProperty("critical")
    CRITICAL,
    /// Adds the notification to the notification list. The screen stays dark and no sound plays.
    @JsonProperty("passive")
    PASSIVE,
    /// Presents the notification even while a Focus suppresses ordinary notifications. Requires the time-sensitive notifications entitlement.
    @JsonProperty("time-sensitive")
    TIME_SENSITIVE
}
