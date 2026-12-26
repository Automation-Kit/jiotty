package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class OctopusCallTest {
    @Test
    void metricTagValues_areDistinct() {
        assertThat(Arrays.stream(OctopusCall.values()).map(OctopusCall::metricTagValue)).doesNotHaveDuplicates();
    }
}
