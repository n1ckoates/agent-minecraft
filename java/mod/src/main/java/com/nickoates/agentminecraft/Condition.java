package com.nickoates.agentminecraft;

import com.google.gson.*;
import java.util.List;

public final class Condition {
    public static boolean matches(JsonObject state, String kind, String value) {
        return switch (kind) {
            case "ready", "menu" -> state.get(kind).getAsBoolean();
            case "item" ->
                    state.getAsJsonArray("hotbar").asList().stream()
                            .anyMatch(i -> item(i.getAsJsonObject(), value));
            case "effect" ->
                    state.getAsJsonArray("effects").asList().stream()
                            .anyMatch(x -> x.getAsString().equals(value));
            default ->
                    state.has(kind)
                            && !state.get(kind).isJsonNull()
                            && state.get(kind).getAsString().equals(value);
        };
    }

    /** Whether a hotbar entry has this item or model ID. */
    public static boolean item(JsonObject entry, String value) {
        return List.of("model", "item").stream()
                .anyMatch(k -> entry.has(k) && entry.get(k).getAsString().equals(value));
    }
}
