package net.yudichev.jiotty.connector.slide;

import net.yudichev.jiotty.appliance.Command;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.util.stream.Stream;

import static net.yudichev.jiotty.appliance.PowerCommand.OFF;
import static net.yudichev.jiotty.appliance.PowerCommand.ON;
import static net.yudichev.jiotty.common.lang.CompletableFutures.completedFuture;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SlideAsApplianceTest {
    @Mock
    private SlideService slideService;

    @ParameterizedTest
    @MethodSource
    void execute_setsThePositionThatTheCommandNames(Command<?> command, double expectedPosition) {
        when(slideService.setSlidePosition(expectedPosition)).thenReturn(completedFuture());
        var appliance = new SlideAsAppliance(slideService, "Bedroom curtain");

        assertThat(appliance.execute(command)).succeedsWithin(Duration.ZERO);
    }

    static Stream<Arguments> execute_setsThePositionThatTheCommandNames() {
        return Stream.of(
                arguments(ON, 1.0),
                arguments(OFF, 0.0),
                arguments(new SetCurtainPositionCommand(0.25), 0.25));
    }
}
