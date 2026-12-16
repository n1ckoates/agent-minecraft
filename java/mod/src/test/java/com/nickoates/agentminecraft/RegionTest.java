package com.nickoates.agentminecraft;

import static org.junit.jupiter.api.Assertions.*;

import java.util.function.Function;
import org.junit.jupiter.api.Test;

class RegionTest {
    @Test
    void inclusiveBoundsAndBatchBudget() {
        assertEquals(Region.MAX_VOLUME, Region.around(-3, 64, 0, 32).volume());
        assertThrows(IllegalArgumentException.class, () -> new Region(2, 0, 0, 1, 0, 0));
        assertThrows(
                IllegalArgumentException.class,
                () -> new Region(Integer.MIN_VALUE, 0, 0, Integer.MAX_VALUE, 0, 0));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        Protocol.parse(
                                """
                                {"v":%d,"op":"batch","steps":[{"op":"scan","radius":"32"},{"op":"scan","radius":"1"}]}
                                """
                                        .formatted(Protocol.VERSION)));
    }

    @Test
    void mergesAlongXOnlyAndPreservesMissingCells() {
        var bounds = new Region(-1, 2, 0, 3, 2, 1);
        Region.Read<String> read =
                (x, y, z) ->
                        switch (x) {
                            case 0 -> null;
                            case 1 -> "air";
                            default -> "stone";
                        };
        var out = bounds.encode(false, read, Function.identity());
        assertEquals("[\"stone\",\"air\"]", out.get("palette").toString());
        assertEquals(8, out.get("matched").getAsInt());
        assertEquals(2, out.get("unknown").getAsInt());
        assertEquals(
                "[[-1,2,0,1,0],[0,2,0,1,-1],[1,2,0,1,1],[2,2,0,2,0],[-1,2,1,1,0],[0,2,1,1,-1],[1,2,1,1,1],[2,2,1,2,0]]",
                out.get("runs").toString());
        var filtered = bounds.encode(true, read, s -> s.equals("air") ? s : null);
        assertEquals(2, filtered.get("matched").getAsInt());
        assertEquals("[[1,2,0,1,0],[1,2,1,1,0]]", filtered.get("runs").toString());
    }

    @Test
    void rejectsPathologicalOutput() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new Region(0, 0, 0, 16384, 0, 0)
                                .encode(false, (x, y, z) -> x % 2, Object::toString));
    }
}
