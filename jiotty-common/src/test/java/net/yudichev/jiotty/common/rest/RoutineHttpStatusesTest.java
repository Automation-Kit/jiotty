package net.yudichev.jiotty.common.rest;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static net.yudichev.jiotty.common.rest.HttpStatuses.FORBIDDEN_403;
import static net.yudichev.jiotty.common.rest.HttpStatuses.NO_CONTENT_204;
import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.HttpStatuses.UNAUTHORIZED_401;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RoutineHttpStatusesTest {
    @Test
    void contains_trueForTheGivenStatusesOnly() {
        RoutineHttpStatuses routineStatuses = RoutineHttpStatuses.of(UNAUTHORIZED_401);

        assertThat(routineStatuses.contains(UNAUTHORIZED_401)).isTrue();
        assertThat(routineStatuses.contains(FORBIDDEN_403)).isFalse();
    }

    @ParameterizedTest
    @ValueSource(ints = {OK_200, NO_CONTENT_204, 0, 99, 600})
    void of_successOrInvalidStatus_isRejected(int status) {
        assertThatThrownBy(() -> RoutineHttpStatuses.of(status)).isInstanceOf(IllegalArgumentException.class).hasMessageContaining(Integer.toString(status));
    }
}
