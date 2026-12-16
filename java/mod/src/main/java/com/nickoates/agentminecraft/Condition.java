package com.nickoates.agentminecraft;

import com.google.gson.*;

import java.util.List;

public final class Condition {
    public static boolean matches(JsonObject state, String kind, String value) {
        return switch (kind) {
            case "ready", "menu" -> state.get(kind).getAsBoolean();
            case "item" ->
                    state.getAsJsonArray("hotbar").asList().stream()
                            .map(JsonElement::getAsJsonObject)
                            .anyMatch(
                                    i ->
                                            List.of("model", "item").stream()
                                                    .anyMatch(
                                                            k ->
                                                                    i.has(k)
                                                                            && i.get(k)
                                                                                    .getAsString()
                                                                                    .equals(
                                                                                            value)));
            case "chat", "effect" ->
                    state.getAsJsonArray(kind.equals("chat") ? "chat" : "effects").asList().stream()
                            .anyMatch(
                                    x ->
                                            kind.equals("chat")
                                                    ? x.getAsString().contains(value)
                                                    : x.getAsString().equals(value));
            default ->
                    state.has(kind)
                            && !state.get(kind).isJsonNull()
                            && state.get(kind).getAsString().equals(value);
        };
    }
}
