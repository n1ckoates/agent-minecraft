package com.nickoates.agentminecraft;

import com.google.gson.*;
import java.util.*;
import java.util.function.Function;

/** Inclusive bounds and row encoding shared by centred and absolute scans. */
public record Region(int x, int y, int z, int endX, int endY, int endZ) {
    public static final int MAX_VOLUME = 65 * 65 * 65;
    private static final int MAX_RUNS = 16384;

    public Region {
        long volume = 1;
        for (long width : new long[] {1L + endX - x, 1L + endY - y, 1L + endZ - z}) {
            if (width <= 0)
                throw new IllegalArgumentException("Expected --from <= --to on every axis");
            volume *= width;
            if (volume > MAX_VOLUME)
                throw new IllegalArgumentException("Scan exceeds " + MAX_VOLUME + " blocks");
        }
        if (x < -30000000
                || endX >= 30000000
                || z < -30000000
                || endZ >= 30000000
                || y < -30000000
                || endY >= 30000000)
            throw new IllegalArgumentException("Scan coordinates outside world limits");
    }

    public int volume() {
        return (endX - x + 1) * (endY - y + 1) * (endZ - z + 1);
    }

    public static Region around(int x, int y, int z, int r) {
        return new Region(x - r, y - r, z - r, x + r, y + r, z + r);
    }

    @FunctionalInterface
    public interface Read<T> {
        T get(int x, int y, int z);
    }

    /** A null cell is unknown, never air. An excluded known cell has no output run. */
    public <T> JsonObject encode(boolean filtered, Read<T> read, Function<T, String> describe) {
        JsonObject out = new JsonObject();
        out.add("from", tuple(x, y, z));
        out.add("to", tuple(endX, endY, endZ));
        var palette = new JsonArray();
        var runs = new JsonArray();
        Map<T, Integer> indices = new HashMap<>();
        int unknown = 0, matched = 0;
        for (int j = y; j <= endY; j++)
            for (int k = z; k <= endZ; k++) {
                int start = x, previous = -1;
                for (int i = x; i <= endX + 1; i++) {
                    int index = -1;
                    if (i <= endX) {
                        T value = read.get(i, j, k);
                        if (value == null) {
                            unknown++;
                            if (!filtered) index = -2;
                        } else {
                            index =
                                    indices.computeIfAbsent(
                                            value,
                                            v -> {
                                                String name = describe.apply(v);
                                                if (name == null) return -1;
                                                palette.add(name);
                                                return palette.size() - 1;
                                            });
                            if (index >= 0) matched++;
                        }
                    }
                    if (index == previous) continue;
                    if (previous != -1) {
                        if (runs.size() >= MAX_RUNS)
                            throw new IllegalArgumentException(
                                    "Too many scan runs. Use a smaller region or specify a block ID.");
                        runs.add(tuple(start, j, k, i - start, previous == -2 ? -1 : previous));
                    }
                    start = i;
                    previous = index;
                }
            }
        out.addProperty("unknown", unknown);
        out.addProperty("matched", matched);
        out.add("palette", palette);
        out.add("runs", runs);
        return out;
    }

    private static JsonArray tuple(int... values) {
        var row = new JsonArray();
        for (int value : values) row.add(value);
        return row;
    }
}
