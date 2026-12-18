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
        var out = bounds.encode(-64, 319, false, read, Function.identity());
        assertEquals("[\"stone\",\"air\"]", out.get("palette").toString());
        assertEquals(8, out.get("matched").getAsInt());
        assertEquals(2, out.get("unknown").getAsInt());
        assertEquals(
                "[[-1,2,0,1,0],[0,2,0,1,-1],[1,2,0,1,1],[2,2,0,2,0],[-1,2,1,1,0],[0,2,1,1,-1],[1,2,1,1,1],[2,2,1,2,0]]",
                out.get("runs").toString());
        var filtered = bounds.encode(-64, 319, true, read, s -> s.equals("air") ? s : null);
        assertEquals(2, filtered.get("matched").getAsInt());
        assertEquals("[[1,2,0,1,0],[1,2,1,1,0]]", filtered.get("runs").toString());
    }

    @Test
    void clipsBothEndsBeforeReadingOrCountingUnloadedBlocks() {
        var bounds = new Region(7, -3, 4, 8, 3, 4);
        Region.Read<String> read =
                (x, y, z) -> {
                    assertTrue(y >= -1 && y <= 0);
                    return x == 7 ? "stone" : null;
                };
        var out = bounds.encode(-1, 0, false, read, Function.identity());
        assertEquals("[7,-1,4]", out.get("from").toString());
        assertEquals("[8,0,4]", out.get("to").toString());
        assertEquals(2, out.get("matched").getAsInt());
        assertEquals(2, out.get("unknown").getAsInt());
        assertEquals(
                "[[7,-1,4,1,0],[8,-1,4,1,-1],[7,0,4,1,0],[8,0,4,1,-1]]",
                out.get("runs").toString());
        var filtered = bounds.encode(-1, 0, true, read, state -> null);
        assertEquals(2, filtered.get("unknown").getAsInt());
        assertTrue(filtered.getAsJsonArray("runs").isEmpty());
    }

    @Test
    void skipsRegionsEntirelyAboveOrBelowBuildHeight() {
        for (int y : new int[] {-66, 321}) {
            var out =
                    Region.around(0, y, 0, 1)
                            .encode(
                                    -64,
                                    319,
                                    false,
                                    (x, layer, z) -> fail("Outside build height"),
                                    Object::toString);
            assertTrue(out.get("from").isJsonNull());
            assertTrue(out.get("to").isJsonNull());
            assertEquals(0, out.get("unknown").getAsInt());
            assertEquals(0, out.get("matched").getAsInt());
            assertTrue(out.getAsJsonArray("runs").isEmpty());
            assertTrue(out.getAsJsonArray("palette").isEmpty());
        }
    }

    @Test
    void rejectsPathologicalOutput() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new Region(0, 0, 0, 16384, 0, 0)
                                .encode(-64, 319, false, (x, y, z) -> x % 2, Object::toString));
    }
}
