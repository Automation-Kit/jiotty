package net.yudichev.jiotty.common.testutil;

import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.config.LoggerConfig;
import org.apache.logging.log4j.message.SimpleMessage;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LogCaptureTest {
    @Test
    void captureByName_capturesEveryLoggerBelowTheName_atTheLevelOrAbove() {
        try (var capture = LogCapture.capture("net.yudichev.jiotty.common.testutil.capturetest", Level.DEBUG)) {
            LogManager.getLogger("net.yudichev.jiotty.common.testutil.capturetest.a.First").debug("first");
            LogManager.getLogger("net.yudichev.jiotty.common.testutil.capturetest.Second").info("second");
            LogManager.getLogger("net.yudichev.jiotty.common.testutil.capturetest.Third").trace("too fine");
            LogManager.getLogger("net.yudichev.jiotty.common.testutil.other.Fourth").info("elsewhere");

            assertThat(capture.lines()).extracting(LogCapture.CapturedLine::message).containsExactly("first", "second");
        }
    }

    @Test
    void captureByClass_capturesTheLoggerOfThatClass() {
        try (var capture = LogCapture.capture(LogCaptureTest.class, Level.INFO)) {
            LogManager.getLogger(LogCaptureTest.class).info("mine");

            assertThat(capture.lines()).singleElement().returns("mine", LogCapture.CapturedLine::message);
        }
    }

    /// [Logger] checks the level first and reads the logger's configuration second. A thread that passes the check before the
    /// capture starts therefore sends the capture a line below the capture's level. The test sends such a line to the configuration directly.
    @Test
    void lineBelowTheLevelThatPassedTheLevelCheckBeforeTheCaptureStarted_isNotCaptured() {
        String loggerName = "net.yudichev.jiotty.common.testutil.latelinetest";
        try (var capture = LogCapture.capture(loggerName, Level.INFO)) {
            LoggerConfig loggerConfig = ((LoggerContext) LogManager.getContext(false)).getConfiguration().getLoggerConfig(loggerName);

            loggerConfig.log(loggerName, LogCaptureTest.class.getName(), null, Level.DEBUG, new SimpleMessage("late"), null);
            loggerConfig.log(loggerName, LogCaptureTest.class.getName(), null, Level.INFO, new SimpleMessage("mine"), null);

            assertThat(capture.lines()).extracting(LogCapture.CapturedLine::message).containsExactly("mine");
        }
    }
}
