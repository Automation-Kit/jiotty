package net.yudichev.jiotty.connector.octopusenergy;

import net.yudichev.jiotty.common.rest.HttpRequestMetricTags;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class OctopusRequestTagTest {
    @ParameterizedTest
    @MethodSource
    void httpMetricTags_holdTheCallAndTheWindow(OctopusCall call, RangeBucket window) {
        assertThat(new OctopusRequestTag(call, window).httpMetricTags()).isEqualTo(HttpRequestMetricTags.of(call, window));
    }

    static Stream<Arguments> httpMetricTags_holdTheCallAndTheWindow() {
        return Stream.of(OctopusCall.values())
                     .flatMap(call -> Stream.of(RangeBucket.values()).map(window -> arguments(call, window)));
    }
}
