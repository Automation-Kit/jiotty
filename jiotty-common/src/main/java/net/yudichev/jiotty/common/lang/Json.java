package net.yudichev.jiotty.common.lang;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.datatype.guava.GuavaModule;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.google.common.io.CharSource;
import com.google.common.io.CharStreams;
import com.google.common.reflect.TypeToken;

import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.Reader;
import java.net.http.HttpResponse;
import java.util.Optional;

import static net.yudichev.jiotty.common.lang.MoreThrowables.asUnchecked;
import static net.yudichev.jiotty.common.lang.MoreThrowables.getAsUnchecked;

public final class Json {
    private static final ObjectMapper mapper = new ObjectMapper()
            .registerModule(new Jdk8Module())
            .registerModule(new JavaTimeModule())
            .registerModule(new GuavaModule());

    private Json() {
    }

    public static JsonNode parse(String json) {
        return getAsUnchecked(() -> mapper.readTree(json));
    }

    public static <T> T parse(String json, Class<T> type) {
        return getAsUnchecked(() -> mapper.readValue(json, type));
    }

    /// Parses `json` from untrusted input, where a body that will not parse is an expected outcome. [#parse(String, Class)] reports such a body as an
    /// unchecked exception, which a caller can tell apart from a real fault only by the exception's cause.
    ///
    /// @param <T> the type to bind `json` to
    /// @return the `type` value that `json` holds, or empty when `json` does not parse as a `type` or is the JSON `null`
    public static <T> Optional<T> tryParse(String json, Class<T> type) {
        try {
            // A body of `null` is well-formed JSON that binds to no value, so it is one of the empty answers rather than a null slipping into the Optional.
            return Optional.ofNullable(mapper.readValue(json, type));
        } catch (JsonProcessingException e) {
            return Optional.empty();
        }
    }

    public static <T> T parse(String json, TypeToken<T> type) {
        return getAsUnchecked(() -> mapper.readValue(json, mapper.getTypeFactory().constructType(type.getType())));
    }

    /// Parses JSON directly from `bytes`, letting Jackson decode UTF-8 in a single streaming pass rather than first allocating an intermediate [String] (a full
    /// char[] copy). Prefer this over [#parse(String, Class)] when the payload is already a byte array — e.g. a size-capped request body read via `readNBytes`.
    public static <T> T parse(byte[] bytes, Class<T> type) {
        return getAsUnchecked(() -> mapper.readValue(bytes, type));
    }

    /// Parses JSON straight out of `chars` — typically a [StringBuilder] the caller has just assembled — reading its characters in place.
    /// Use when the payload was built up piecewise and [CharSequence#toString()] would be a whole second copy of it purely to satisfy the parser.
    public static <T> T parse(CharSequence chars, Class<T> type) {
        return getAsUnchecked(() -> mapper.readValue(CharSource.wrap(chars).openStream(), type));
    }

    /// Parses JSON read directly from `reader`, avoiding the intermediate [String]/byte-array copy that reading the whole payload into memory first would
    /// incur. Jackson reads `reader` to completion and closes it. A caller holding a byte stream wraps it in an [InputStreamReader] with the desired charset.
    public static <T> T parse(Reader reader, Class<T> type) {
        return getAsUnchecked(() -> mapper.readValue(reader, type));
    }

    /// Generic-type-aware counterpart to [#parse(Reader, Class)]: pass a [TypeToken] to capture parameterised element types.
    public static <T> T parse(Reader reader, TypeToken<T> type) {
        return getAsUnchecked(() -> mapper.readValue(reader, mapper.getTypeFactory().constructType(type.getType())));
    }

    /// Binds an already-parsed [JsonNode] to `type`. Use this method for a payload with one island of arbitrary shape, such as a tool call's arguments or a
    /// webhook's provider-specific body. The enclosing type keeps such an island as a tree, because the island's shape depends on another value in the
    /// payload.
    ///
    /// @param <T> the type to bind `node` to
    public static <T> T convert(JsonNode node, Class<T> type) {
        return getAsUnchecked(() -> mapper.treeToValue(node, type));
    }

    public static ObjectNode object() {
        return mapper.createObjectNode();
    }

    public static String stringify(Object value) {
        return getAsUnchecked(() -> mapper.writeValueAsString(value));
    }

    /// Streams the JSON-encoded form of `value` directly into `output`. Jackson uses an internal small buffer; no full-payload [String] or byte array is
    /// allocated on the caller's side. Useful for piping straight into an [HttpResponse] body, a `ServletOutputStream`, a `GZIPOutputStream`,
    /// or any other sink whose lifetime the caller manages.
    public static void writeTo(OutputStream output, Object value) {
        asUnchecked(() -> mapper.writeValue(output, value));
    }

    /// Streams the JSON-encoded form of `value` straight into `output` — typically a [StringBuilder] the caller is assembling a larger document in. Use when
    /// the encoded form is destined for a buffer the caller already holds: [#stringify] would materialise the whole payload as a [String] only for the caller
    /// to copy it across and drop it.
    public static void writeTo(Appendable output, Object value) {
        asUnchecked(() -> mapper.writeValue(CharStreams.asWriter(output), value));
    }

    /// Streams `value` into `output` through a writer built once by [#createWriterFor], skipping the per-value reflective type lookup the untyped
    /// [#writeTo(Appendable, Object)] performs on every call. Use this wherever the value's type is known up front, which is most places.
    ///
    /// @param writer a writer for `value`'s type, held in a `static final` field by the caller
    public static void writeTo(Appendable output, ObjectWriter writer, Object value) {
        asUnchecked(() -> writer.writeValue(CharStreams.asWriter(output), value));
    }

    /// Creates an [ObjectWriter] pre-configured for the given Java type. The writer caches Jackson's serialiser graph for `type` once. Each
    /// `writer.writeValue(...)` call then skips the per-value reflective type lookup that [#stringify] and [#writeTo] perform on every call.
    ///
    /// Intended for hot-path JSON emission where the value's static type is known up front and the same writer serves many writes. Examples are a typed
    /// HTTP response payload, a recurring SSE frame shape and a per-row recordable. Keep the returned writer in a `static final` or constructor-frozen field.
    /// A call of this method on every write repeats the lookup that the writer exists to skip.
    ///
    /// @param type the value's compile-time type, including any generic parameters captured via [TypeToken] (e.g. `new TypeToken<Map<String, List<Row>>>() {}`)
    /// @return a thread-safe writer for `type`
    public static ObjectWriter createWriterFor(TypeToken<?> type) {
        return getAsUnchecked(() -> mapper.writerFor(mapper.constructType(type.getType())));
    }

    /// The same for a type with no generic parameters, which is most of them — `createWriterFor(Resp.class)` rather than
    /// `createWriterFor(new TypeToken<Resp>() {})`.
    ///
    /// @param type the value's compile-time type
    /// @return a thread-safe writer for `type`
    public static ObjectWriter createWriterFor(Class<?> type) {
        return getAsUnchecked(() -> mapper.writerFor(type));
    }

    /// Returns an [ObjectReader] for `type`, caching Jackson's deserialiser for it once. Keep it in a `static final` field.
    ///
    /// @param type the value's compile-time type
    /// @return a thread-safe reader for `type`
    public static ObjectReader createReaderFor(Class<?> type) {
        return mapper.readerFor(type);
    }
}
