package net.yudichev.jiotty.user.ui.options;

import net.yudichev.jiotty.common.geo.LatLon;
import net.yudichev.jiotty.common.lang.Append;
import net.yudichev.jiotty.common.lang.StringFormattable;
import net.yudichev.jiotty.common.security.LogRedaction;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static net.yudichev.jiotty.common.security.LogRedaction.appendRedacted;

/// These DTOs are rendered for logging via [Object#toString()] / [StringFormattable#formatTo(Appendable)], with their PII-bearing values redacted. Those
/// are the values that a user typed or picked and that can carry personal data: [Text#value()], [TextArea#value()], [Time#value()], the [Location]
/// coordinate, and the [MultiSelect] calendar/driver ids and names. The fields logged verbatim are fixed, non-identifying values:
/// - the structural fields that every option carries: [OptionDto#type()], [OptionDto#key()], [OptionDto#label()], [OptionDto#tabName()],
///   [OptionDto#order()] and [OptionDto#tags()];
/// - the app-defined [Duration] hint fields: [Duration#placeholder()], [Duration#help()] and [Duration#valueHuman()];
/// - [Select#options()], [Select#value()] and [MultiSelect#allOptionsComplete()].
///
/// The real values are always carried by the record components themselves.
public final class StandardOptionDtos {
    private StandardOptionDtos() {
    }

    private static void appendCommon(Appendable appendable,
                                     String recordName,
                                     String type,
                                     String key,
                                     String label,
                                     String tabName,
                                     int order,
                                     Set<String> tags) {
        Append.to(appendable, recordName);
        Append.to(appendable, "[type=");
        Append.to(appendable, type);
        Append.to(appendable, ", key=");
        Append.to(appendable, key);
        Append.to(appendable, ", label=");
        Append.to(appendable, label);
        Append.to(appendable, ", tabName=");
        Append.to(appendable, tabName);
        Append.to(appendable, ", order=");
        Append.to(appendable, order);
        Append.to(appendable, ", tags=");
        Append.to(appendable, tags);
    }

    public record Text(String type, String key, String label, String tabName, int order, Set<String> tags, String value)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(128);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "Text", type, key, label, tabName, order, tags);
            Append.to(appendable, ", value=");
            appendRedacted(appendable, value);
            Append.to(appendable, ']');
        }
    }

    public record TextArea(String type, String key, String label, String tabName, int order, Set<String> tags, int rows, String value)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(128);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "TextArea", type, key, label, tabName, order, tags);
            Append.to(appendable, ", rows=");
            Append.to(appendable, rows);
            Append.to(appendable, ", value=");
            appendRedacted(appendable, value);
            Append.to(appendable, ']');
        }
    }

    public record Checkbox(String type, String key, String label, String tabName, int order, Set<String> tags, boolean checked)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(128);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "Checkbox", type, key, label, tabName, order, tags);
            Append.to(appendable, ", checked=");
            Append.to(appendable, checked);
            Append.to(appendable, ']');
        }
    }

    public record Time(String type, String key, String label, String tabName, int order, Set<String> tags, String value)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(128);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "Time", type, key, label, tabName, order, tags);
            Append.to(appendable, ", value=");
            appendRedacted(appendable, value);
            Append.to(appendable, ']');
        }
    }

    public record Duration(String type,
                           String key,
                           String label,
                           String tabName,
                           int order,
                           Set<String> tags,
                           String placeholder,
                           String help,
                           String valueHuman)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(160);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "Duration", type, key, label, tabName, order, tags);
            Append.to(appendable, ", placeholder=");
            Append.to(appendable, placeholder);
            Append.to(appendable, ", help=");
            Append.to(appendable, help);
            Append.to(appendable, ", valueHuman=");
            Append.to(appendable, valueHuman);
            Append.to(appendable, ']');
        }
    }

    /// The DTO of a [SelectOption].
    ///
    /// @param type    the [OptionDto#type()], the same for every [Select]
    /// @param key     the option's key
    /// @param label   the option's name
    /// @param tabName the tab that lists the option
    /// @param order   the option's position on its tab
    /// @param tags    the option's tags
    /// @param options the ids of the choices, which must hold no personal data
    /// @param value   the id of the chosen choice; `null` while the option holds no value
    public record Select(String type,
                         String key,
                         String label,
                         String tabName,
                         int order,
                         Set<String> tags,
                         List<String> options,
                         @Nullable String value)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(160);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "Select", type, key, label, tabName, order, tags);
            Append.to(appendable, ", options=");
            Append.to(appendable, options);
            Append.to(appendable, ", value=");
            Append.to(appendable, value);
            Append.to(appendable, ']');
        }
    }

    public record MultiSelect(String type,
                              String key,
                              String label,
                              String tabName,
                              int order,
                              Set<String> tags,
                              Map<String, String> allOptions,
                              boolean allOptionsComplete,
                              List<String> selectedIds)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(192);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "MultiSelect", type, key, label, tabName, order, tags);
            Append.to(appendable, ", allOptions=");
            Append.to(appendable, allOptions, LogRedaction::appendRedacted, LogRedaction::appendRedacted);
            Append.to(appendable, ", allOptionsComplete=");
            Append.to(appendable, allOptionsComplete);
            Append.to(appendable, ", selectedIds=");
            Append.to(appendable, selectedIds, LogRedaction::appendRedacted);
            Append.to(appendable, ']');
        }
    }

    public record Location(String type, String key, String label, String tabName, int order, Set<String> tags, @Nullable LatLon value)
            implements OptionDto, StringFormattable {
        @Override
        public String toString() {
            return toString(128);
        }

        @Override
        public void formatTo(Appendable appendable) {
            appendCommon(appendable, "Location", type, key, label, tabName, order, tags);
            Append.to(appendable, ", value=");
            appendRedacted(appendable, value);
            Append.to(appendable, ']');
        }
    }
}
