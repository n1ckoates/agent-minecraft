package com.nickoates.agentminecraft;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

class ConditionTest {
    @Test
    void waitsDistinguishPlayFromPackReadiness() {
        var state =
                JsonParser.parseString(
                                """
                                {"menu":false,"ready":true,"world":"demo:house","screen":null,
                                 "chat":["welcome home"],"effects":["demo:light"],
                                 "hotbar":[{"slot":3,"item":"minecraft:stick","model":"demo:torch"},{"slot":4,"item":"minecraft:sand"}]}
                                """)
                        .getAsJsonObject();
        assertTrue(Condition.matches(state, "ready", ""));
        assertFalse(Condition.matches(state, "menu", ""));
        assertTrue(Condition.matches(state, "world", "demo:house"));
        assertFalse(Condition.matches(state, "screen", "null"));
        assertTrue(Condition.matches(state, "chat", "home"));
        assertFalse(Condition.matches(state, "effect", "light"));
        assertTrue(Condition.matches(state, "effect", "demo:light"));
        assertTrue(Condition.matches(state, "item", "demo:torch"));
        assertTrue(Condition.matches(state, "item", "minecraft:sand"));
        assertFalse(Condition.matches(state, "item", "demo:camera"));
    }
}
