package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;

/** Worker arguments, without a GPU. */
class EffectLabTest {
    @Test
    void entriesKeepOrderAndRepeatsAndIgnoreTrailingEmptyEntries() {
        assertEquals(
                List.of("demo:a", "demo:b", "demo:a"), EffectLab.entries("demo:a,demo:b,demo:a"));
        assertEquals(List.of("0", "3"), EffectLab.entries("0,3,"));
        assertEquals(List.of("", "3"), EffectLab.entries(",3"));
        assertEquals(List.of("0", "", "3"), EffectLab.entries("0,,3"));
        assertEquals(List.of(""), EffectLab.entries(""));
    }
}
