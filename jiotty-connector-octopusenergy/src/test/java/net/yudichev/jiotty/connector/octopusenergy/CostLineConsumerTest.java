package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;

class CostLineConsumerTest {
    /// A label whose first word is neither "Home" nor "EV", even if it differs from them only in case, is [CostLineConsumer#UNRECOGNISED].
    @ParameterizedTest
    @CsvSource(textBlock = """
                           Home Low Rate,    HOME
                           Home,             HOME
                           EV Standard Rate, EV
                           EV,               EV
                           ev low rate,      UNRECOGNISED
                           HOME Low Rate,    UNRECOGNISED
                           EVening Rate,     UNRECOGNISED
                           Battery Rate,     UNRECOGNISED
                           '',               UNRECOGNISED
                           """)
    void fromLabel_readsTheConsumerFromTheExactFirstWord(String label, CostLineConsumer expectedConsumer) {
        assertThat(CostLineConsumer.fromLabel(label)).isEqualTo(expectedConsumer);
    }
}
