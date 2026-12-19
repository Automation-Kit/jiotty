package net.yudichev.jiotty.connector.octopusenergy;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class AddressCheckOutcomeTest {
    @Test
    void tagValues_areDistinct() {
        assertThat(Arrays.stream(AddressCheckOutcome.values()).map(AddressCheckOutcome::tagValue)).doesNotHaveDuplicates();
    }
}
