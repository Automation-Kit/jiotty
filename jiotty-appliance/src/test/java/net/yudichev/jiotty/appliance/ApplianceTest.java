package net.yudichev.jiotty.appliance;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class ApplianceTest {
    static Stream<Arguments> treatsACancellationAnywhereInTheCausalChainAsSuperseded() {
        return Stream.of(arguments(new RuntimeException("slide unreachable"), false),
                         arguments(new CompletionException(new RuntimeException("slide unreachable")), false),
                         arguments(new CancellationException("superseded"), true),
                         arguments(new CompletionException(new CancellationException("superseded")), true));
    }

    @ParameterizedTest
    @MethodSource
    void treatsACancellationAnywhereInTheCausalChainAsSuperseded(Throwable failure, boolean expectedSuperseded) {
        assertThat(Appliance.isSuperseded(failure)).isEqualTo(expectedSuperseded);
    }
}
