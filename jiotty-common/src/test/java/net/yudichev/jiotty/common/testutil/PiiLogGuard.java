package net.yudichev.jiotty.common.testutil;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Throwables;
import net.yudichev.jiotty.common.lang.StringFormattable;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static com.google.common.base.Preconditions.checkNotNull;

/// A log appender that records log lines carrying personal data, so that the test run that produced such a line can fail. The appender works from what
/// the loggers render, so a value class whose [Object#toString()] or [StringFormattable#formatTo] leaks is caught the first time a test logs it.
///
/// @implNote a violation carries the message's format string, which keeps the personal data out of the build output. Identical violations collapse.
///           The appender records a violation to be reported later, because such lines are mostly logged on executor threads. A throw there would reach
///           the application's error handling and arrive as an alert or a hung future.
final class PiiLogGuard extends AbstractAppender {
    /// Every distinct violation that this JVM has produced. A leaking statement in a hot loop enqueues once, so the size of [#PENDING] is bounded by the number
    /// of leaking statements.
    private static final Set<String> SEEN = ConcurrentHashMap.newKeySet();
    /// Violations awaiting a report. Filled on whichever thread logged the line — a test thread, an executor task, a Jetty worker — and drained on the JUnit
    /// thread that runs `afterEach`; the guard owns neither, so the two cannot be merged onto one.
    private static final Queue<String> PENDING = new ConcurrentLinkedQueue<>();
    @VisibleForTesting
    static final String EMAIL_ADDRESS = "email address";
    @VisibleForTesting
    static final String VIN = "VIN";
    @VisibleForTesting
    static final String PRECISE_COORDINATE = "precise coordinate";
    /// Each detector must visit a line's characters a bounded number of times. The guard scans every line that the tests log at DEBUG, and that scanning
    /// takes most of a test run's CPU time.
    private static final List<PiiDetector> DETECTORS = List.of(
            // Matching starts at the `@` and looks behind it for the local part. A leading `[\w.%+-]+` is retried from every character of a long word, and its
            // cost then grows with the square of the word's length.
            new PiiDetector(EMAIL_ADDRESS, finds(Pattern.compile("@(?<=[\\w.%+-]@)[\\w-]+\\.[A-Za-z]{2,}"))),
            new PiiDetector(VIN, PiiLogGuard::containsVin),
            // Four decimal places locate a building, and every coordinate this codebase renders carries one of these labels. Two bare decimals side by side
            // are far more often a pair of prices, which is why the label is part of the match. Matching starts at the `l` and checks the word boundary
            // behind it, which keeps the scan to one boundary test per `l` in the line.
            new PiiDetector(PRECISE_COORDINATE,
                            finds(Pattern.compile("(?i)l(?<=\\bl)(?:at|atitude|on|ng|ongitude)\\W{0,3}-?\\d{1,3}\\.\\d{4,}"))));

    PiiLogGuard() {
        super("piiLogGuard", null, null, true, Property.EMPTY_ARRAY);
    }

    /// Returns the kind of personal data `text` carries, or empty when it carries no personal data.
    static Optional<String> scan(CharSequence text) {
        for (PiiDetector detector : DETECTORS) {
            if (detector.presenceCheck().test(text)) {
                return Optional.of(detector.category());
            }
        }
        return Optional.empty();
    }

    private static Predicate<CharSequence> finds(Pattern pattern) {
        return text -> pattern.matcher(text).find();
    }

    /// Searches `text` for a VIN, a word (a run of `\w` characters) that has:
    ///
    /// - 17 characters, each a digit or a capital letter other than I, O and Q
    /// - at least one digit, unlike a 17-letter word
    /// - at least two letters, unlike the digits-then-`E` tail of `4.1544036666607553E-4`
    ///
    /// @return whether a word of `text` is a VIN
    /// @implNote one pass over the words of `text`, testing each word boundary once
    private static boolean containsVin(CharSequence text) {
        int wordStart = 0;
        int length = text.length();
        for (int i = 0; i <= length; i++) {
            if (i == length || !isWordChar(text.charAt(i))) {
                if (i - wordStart == 17 && isVin(text, wordStart, i)) {
                    return true;
                }
                wordStart = i + 1;
            }
        }
        return false;
    }

    /// Matches the regular expression `\w`.
    private static boolean isWordChar(char c) {
        return c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
    }

    private static boolean isVin(CharSequence text, int start, int end) {
        int digits = 0;
        int letters = 0;
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c >= '0' && c <= '9') {
                digits++;
            } else if (c >= 'A' && c <= 'Z' && c != 'I' && c != 'O' && c != 'Q') {
                letters++;
            } else {
                return false;
            }
        }
        return digits >= 1 && letters >= 2;
    }

    /// Returns the violations recorded since the previous call, in the order they arrived, and forgets them. Each is returned exactly once in a JVM: the
    /// queue gives up one element per [Queue#poll()], so a line logged while a drain is in flight joins the next drain.
    static Set<String> drainViolations() {
        var drained = new LinkedHashSet<String>();
        for (String violation = PENDING.poll(); violation != null; violation = PENDING.poll()) {
            drained.add(violation);
        }
        return drained;
    }

    @Override
    public void append(LogEvent event) {
        record(event, event.getMessage().getFormattedMessage());
        Throwable thrown = event.getThrown();
        if (thrown != null) {
            Throwables.getCausalChain(thrown).forEach(cause -> record(event, String.valueOf(cause.getMessage())));
        }
    }

    // getFormat() is deprecated in favour of getFormattedMessage(), which is precisely the rendering that carries the personal data; the format string is
    // what identifies the statement without reproducing it.
    @SuppressWarnings("deprecation")
    private static void record(LogEvent event, CharSequence text) {
        scan(text).ifPresent(category -> {
            String description =
                    category + " reached a log line from " + event.getLoggerName() + ", whose message is \"" + event.getMessage().getFormat() + '"';
            if (SEEN.add(description)) {
                PENDING.add(description);
            }
        });
    }

    private record PiiDetector(String category, Predicate<CharSequence> presenceCheck) {
        PiiDetector {
            checkNotNull(category);
            checkNotNull(presenceCheck);
        }
    }
}
