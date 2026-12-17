package net.yudichev.jiotty.connector.anthropic;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import net.yudichev.jiotty.common.lang.PublicImmutablesStyle;
import org.immutables.value.Value;

import java.util.Optional;

import static com.fasterxml.jackson.annotation.JsonInclude.Include.NON_ABSENT;

/// Whether the model may answer with a `text` block or must call one of the tools.
///
/// With `any`, a turn always ends in a tool call and never in a `text` block. A caller whose tools are the caller's whole output contract then never has to
/// detect a `text` block that the caller cannot use. The tools must cover every outcome for that, "I cannot do this" included.
@Value.Immutable
@PublicImmutablesStyle
@JsonSerialize
@JsonInclude(NON_ABSENT)
interface BaseToolChoice {
    /// `auto` lets the model choose between prose and a call, `any` requires some call, `tool` requires the one named in [#name].
    @Value.Parameter
    String type();

    /// The tool the model is forced to call; set only with type `tool`.
    Optional<String> name();
}
