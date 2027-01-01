package net.yudichev.jiotty.connector.expopush;

import com.fasterxml.jackson.annotation.JsonProperty;

public enum ExpoPushPriority {
    /// [#NORMAL] on Android and [#HIGH] on iOS.
    @JsonProperty("default")
    DEFAULT,
    /// Android may delay the message while the device is idle.
    @JsonProperty("normal")
    NORMAL,
    @JsonProperty("high")
    HIGH
}
