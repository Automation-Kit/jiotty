package net.yudichev.jiotty.connector.octopusenergy;

/// The consumer of a [CostLine]'s energy, read from the first word of [CostLine#label()].
public enum CostLineConsumer {
    /// The home, from a line whose label starts with the word "Home", such as "Home Low Rate".
    HOME,
    /// The car, from a line whose label starts with the word "EV", such as "EV Standard Rate".
    EV,
    /// A line whose label starts with any other word, or is empty.
    UNRECOGNISED;

    /// @return the consumer that a cost line's `label` names by its first word, matched exactly, or [#UNRECOGNISED] when it names none
    static CostLineConsumer fromLabel(String label) {
        int firstWordEnd = label.indexOf(' ');
        return switch (firstWordEnd < 0 ? label : label.substring(0, firstWordEnd)) {
            case "Home" -> HOME;
            case "EV" -> EV;
            default -> UNRECOGNISED;
        };
    }
}
