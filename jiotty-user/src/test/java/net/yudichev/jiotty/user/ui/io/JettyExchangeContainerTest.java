package net.yudichev.jiotty.user.ui.io;

import net.yudichev.jiotty.common.lang.Closeable;
import org.eclipse.jetty.ee10.servlet.ServletContextRequest;
import org.eclipse.jetty.util.thread.Scheduler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;

import static java.util.concurrent.TimeUnit.NANOSECONDS;
import static org.mockito.Answers.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JettyExchangeContainerTest {
    private static final Runnable TASK = () -> {};

    @Mock(answer = RETURNS_DEEP_STUBS)
    private ServletContextRequest request;
    @Mock
    private Scheduler scheduler;
    @Mock
    private Scheduler.Task scheduledTask;
    private JettyExchangeContainer container;

    @BeforeEach
    void setUp() {
        when(request.getComponents().getScheduler()).thenReturn(scheduler);
        container = new JettyExchangeContainer(request);
    }

    @Test
    void schedulesOnTheServersTimerAndCancelsOnClose() {
        Duration delay = Duration.ofSeconds(5);
        when(scheduler.schedule(TASK, delay.toNanos(), NANOSECONDS)).thenReturn(scheduledTask);

        Closeable schedule = container.schedule(delay, TASK);
        schedule.close();

        verify(scheduledTask).cancel();
    }

    @Test
    void schedulesADelayLongerThanTheLongestNanosecondCountAtTheLongestNanosecondCount() {
        when(scheduler.schedule(TASK, Long.MAX_VALUE, NANOSECONDS)).thenReturn(scheduledTask);

        Closeable schedule = container.schedule(Duration.ofNanos(Long.MAX_VALUE).plusDays(1), TASK);
        schedule.close();

        verify(scheduledTask).cancel();
    }
}
