package net.yudichev.jiotty.connector.pushover;

import net.yudichev.jiotty.common.rest.HttpClientFactory;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;

import static net.yudichev.jiotty.common.rest.HttpStatuses.OK_200;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.formValuesByFieldName;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.response;
import static net.yudichev.jiotty.common.rest.OkHttpStubs.stubCalls;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PushoverUserAlerterTest {
    @Mock
    private HttpClientFactory httpClientFactory;
    @Mock
    private OkHttpClient httpClient;
    private List<Request> requests;
    private @Nullable PushoverUserAlerter alerter;

    @BeforeEach
    void setUp() {
        when(httpClientFactory.newClient(PushoverUserAlerter.HTTP_SERVICE)).thenReturn(httpClient);
        requests = stubCalls(httpClient, request -> response(request, OK_200, "{\"status\": 1}"));
        alerter = new PushoverUserAlerter("api-token", httpClientFactory);
        alerter.start();
    }

    @AfterEach
    void tearDown() {
        if (alerter != null) {
            alerter.stop();
        }
    }

    @Test
    void sendAlert_postsTheMessageToTheUser() {
        alerter.sendAlert(() -> "user-token", MessagePriority.HIGH, "the text");

        assertThat(requests).singleElement().satisfies(request -> {
            assertThat(request.url()).hasToString("https://api.pushover.net/1/messages.json");
            assertThat(formValuesByFieldName(request)).containsExactlyInAnyOrderEntriesOf(Map.of("token", "api-token",
                                                                                                 "user", "user-token",
                                                                                                 "message", "the text",
                                                                                                 "sound", "updown",
                                                                                                 "priority", "1"));
        });
    }

    @Test
    void sendAlert_emergency_isRepeatedEveryHalfMinuteForFiveMinutes() {
        alerter.sendAlert(() -> "user-token", MessagePriority.EMERGENCY, "the text");

        assertThat(requests).singleElement().satisfies(request -> assertThat(formValuesByFieldName(request)).containsEntry("priority", "2")
                                                                                                            .containsEntry("retry", "30")
                                                                                                            .containsEntry("expire", "300"));
    }
}
