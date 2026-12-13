package dev.agentmc;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonParser;

import org.junit.jupiter.api.Test;

import java.util.List;

class MainTest {
    @Test
    void windowVisibilityIsIndependentOfLauncherLifetime() {
        assertEquals(
                new Main.Launch("AgentMC", false, false), Main.Launch.parse(List.of("launch")));
        assertEquals(
                new Main.Launch("Scout", true, false),
                Main.Launch.parse(List.of("launch", "--foreground", "--player", "Scout")));
        assertEquals(
                new Main.Launch("Scout", false, true),
                Main.Launch.parse(List.of("launch", "--player", "Scout", "--headed")));
        assertEquals(
                new Main.Launch("AgentMC", true, true),
                Main.Launch.parse(List.of("launch", "--headed", "--foreground")));
    }

    @Test
    void malformedLaunchOptionsFailBeforeStartingAClient() {
        for (var args :
                List.of(
                        List.of("launch", "--player"),
                        List.of("launch", "--player", "--headed"),
                        List.of("launch", "--player", "Scout", "--player", "Other"),
                        List.of("launch", "--unknown")))
            assertThrows(IllegalArgumentException.class, () -> Main.Launch.parse(args));
    }

    @Test
    void addressesAlwaysReduceToALocalPort() {
        assertEquals(25565, Main.port("localhost"));
        assertEquals(1, Main.port("127.0.0.1:1"));
        assertEquals(65535, Main.port("localhost:65535"));
        for (String s :
                List.of(
                        "localhost:0",
                        "localhost:65536",
                        "127.0.0.1:3/foo",
                        "localhost.example",
                        "localhost:",
                        "192.168.1.1",
                        "localhost@elsewhere.org"))
            assertThrows(IllegalArgumentException.class, () -> Main.port(s));
    }

    @Test
    void sessionNamesAreLocalAndBounded() {
        for (String s : List.of("..", "./name", "one/two", "", "x".repeat(25)))
            assertThrows(IllegalArgumentException.class, () -> new Main(s));
        assertDoesNotThrow(() -> new Main("player-2_a"));
    }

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
