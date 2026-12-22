package dev.ishaanko.worldarchive.support;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Strict readers for Gson objects: a field of the wrong type is an error, never a default. An absent or null field is
 * empty. Each store passes the factory of its own exception; the cause may be null.
 */
public final class JsonFields<E extends Exception> {
    private final BiFunction<String, Throwable, ? extends E> errors;

    public JsonFields(BiFunction<String, Throwable, ? extends E> errors) {
        this.errors = errors;
    }

    public JsonObject parseObject(String json, String description) throws E {
        JsonElement parsed;
        try {
            parsed = JsonParser.parseString(json);
        } catch (JsonParseException exception) {
            throw failure(description + " is not valid JSON", exception);
        }
        if (!parsed.isJsonObject()) {
            throw failure(description + " must be a JSON object", null);
        }
        return parsed.getAsJsonObject();
    }

    public JsonObject requiredObject(JsonObject object, String name) throws E {
        return optionalObject(object, name).orElseThrow(() -> missing("object", name));
    }

    public Optional<JsonObject> optionalObject(JsonObject object, String name) throws E {
        return optional(object, name, "an object", JsonElement::isJsonObject, JsonElement::getAsJsonObject);
    }

    public JsonArray requiredArray(JsonObject object, String name) throws E {
        JsonElement element = object.get(name);
        if (element == null || !element.isJsonArray()) {
            throw missing("array", name);
        }
        return element.getAsJsonArray();
    }

    public List<JsonObject> requiredObjects(JsonObject object, String name) throws E {
        return elements(object, name, "an array of objects", JsonElement::isJsonObject, JsonElement::getAsJsonObject);
    }

    public List<String> requiredStrings(JsonObject object, String name) throws E {
        return elements(object, name, "an array of strings", JsonFields::isString, JsonElement::getAsString);
    }

    public String requiredString(JsonObject object, String name) throws E {
        return optionalString(object, name).orElseThrow(() -> missing("string", name));
    }

    public Optional<String> optionalString(JsonObject object, String name) throws E {
        return optional(object, name, "a string", JsonFields::isString, JsonElement::getAsString);
    }

    public boolean requiredBoolean(JsonObject object, String name) throws E {
        return optionalBoolean(object, name).orElseThrow(() -> missing("boolean", name));
    }

    public Optional<Boolean> optionalBoolean(JsonObject object, String name) throws E {
        return optional(object, name, "a boolean",
                element -> element.isJsonPrimitive() && element.getAsJsonPrimitive().isBoolean(),
                JsonElement::getAsBoolean);
    }

    public long requiredLong(JsonObject object, String name) throws E {
        return integer(object, name).orElseThrow(() -> missing("integer", name)).longValue();
    }

    public int requiredInt(JsonObject object, String name) throws E {
        return optionalInt(object, name).orElseThrow(() -> missing("integer", name));
    }

    public Optional<Integer> optionalInt(JsonObject object, String name) throws E {
        Optional<BigDecimal> value = integer(object, name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(value.get().intValueExact());
        } catch (ArithmeticException exception) {
            throw failure("Integer field is out of range: " + name, null);
        }
    }

    public Instant requiredInstant(JsonObject object, String name) throws E {
        String value = requiredString(object, name);
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException exception) {
            throw failure("Field is not an ISO-8601 instant: " + name, exception);
        }
    }

    public <T extends Enum<T>> T requiredEnum(JsonObject object, String name, Class<T> type) throws E {
        String value = requiredString(object, name);
        try {
            return Enum.valueOf(type, value);
        } catch (IllegalArgumentException exception) {
            throw failure("Field has an unknown value: " + name, exception);
        }
    }

    /** A number that is exactly a {@code long}: no fraction and no overflow. */
    private Optional<BigDecimal> integer(JsonObject object, String name) throws E {
        Optional<String> number = optional(object, name, "an integer",
                element -> element.isJsonPrimitive() && element.getAsJsonPrimitive().isNumber(),
                JsonElement::getAsString);
        if (number.isEmpty()) {
            return Optional.empty();
        }
        try {
            BigDecimal value = new BigDecimal(number.get());
            value.longValueExact();
            return Optional.of(value);
        } catch (ArithmeticException | NumberFormatException exception) {
            throw failure("Field is not an exact integer: " + name, exception);
        }
    }

    private <T> Optional<T> optional(
            JsonObject object, String name, String type, Predicate<JsonElement> typed, Function<JsonElement, T> read)
            throws E {
        JsonElement element = object.get(name);
        if (element == null || element.isJsonNull()) {
            return Optional.empty();
        }
        if (!typed.test(element)) {
            throw invalid(type, name);
        }
        return Optional.of(read.apply(element));
    }

    private <T> List<T> elements(
            JsonObject object, String name, String type, Predicate<JsonElement> typed, Function<JsonElement, T> read)
            throws E {
        List<T> values = new ArrayList<>();
        for (JsonElement element : requiredArray(object, name)) {
            if (!typed.test(element)) {
                throw invalid(type, name);
            }
            values.add(read.apply(element));
        }
        return values;
    }

    private static boolean isString(JsonElement element) {
        return element.isJsonPrimitive() && element.getAsJsonPrimitive().isString();
    }

    private E missing(String type, String name) {
        return failure("Required " + type + " field is missing or invalid: " + name, null);
    }

    private E invalid(String type, String name) {
        return failure("Field must be " + type + ": " + name, null);
    }

    private E failure(String message, Throwable cause) {
        return errors.apply(message, cause);
    }
}
