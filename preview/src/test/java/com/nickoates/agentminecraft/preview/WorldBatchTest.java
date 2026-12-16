package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

class WorldBatchTest {
    @TempDir Path dir;

    private static final WorldView SETTINGS =
            new WorldView(0, 0, 0, 0, 0, 48, 30, 70, 2, false, .5, false, 24);
    private static final WorldBatch.Defaults DEFAULTS =
            new WorldBatch.Defaults(SETTINGS, false, null, List.of(10));

    private static List<WorldBatch.Shot> parse(String json) {
        return WorldBatch.parse(json, DEFAULTS);
    }

    @Test
    void recordsOverrideCommandLineSettings() {
        var defaults = new WorldBatch.Defaults(SETTINGS, true, "demo:grade", List.of(4));
        var shots =
                WorldBatch.parse(
                        """
                        [{"name": "hall", "position": [0.5, 64, 19.5], "yaw": 180, "pitch": -6},
                         {"name": "Roof.2", "position": [1, 2, 3], "yaw": 90, "pitch": 30, "feet": false, "size": "64x40",
                          "fov": 50, "samples": 1, "time": "night", "brightness": 0, "fullbright": true, "distance": 12,
                          "effects": ["eby:manor", "finder"], "ticks": [0, 5]},
                         {"name": "plain", "position": [0, 0, 0], "yaw": 0, "pitch": 0, "size": [20, 10], "effects": null}]
                        """,
                        defaults);
        WorldView hall = shots.get(0).view();
        assertEquals(65.62, hall.y(), 1e-9);
        assertEquals(48, hall.width());
        assertEquals("demo:grade", shots.get(0).effects());
        assertEquals(List.of(4), shots.get(0).ticks());
        assertEquals(
                new WorldView(1, 2, 3, 90, 30, 64, 40, 50, 1, true, 0, true, 12),
                shots.get(1).view());
        assertEquals("eby:manor,minecraft:finder", shots.get(1).effects());
        assertEquals(List.of(0, 5), shots.get(1).ticks());
        assertEquals(20, shots.get(2).view().width());
        assertNull(shots.get(2).effects());
    }

    @Test
    void rejectsAmbiguousOrMistypedRecords() {
        String ok = "\"position\": [0, 0, 0], \"yaw\": 0, \"pitch\": 0";
        for (String bad :
                List.of(
                        "{}",
                        "[]",
                        "[{\"name\": \"a\", " + ok + "}, {\"name\": \"A\", " + ok + "}]",
                        "[{\"name\": \"contact-sheet\", " + ok + "}]",
                        "[{\"name\": \"../up\", " + ok + "}]",
                        "[{\"name\": \"a\", " + ok + ", \"yawn\": 3}]",
                        "[{\"name\": \"a\", \"position\": [0, 0], \"yaw\": 0, \"pitch\": 0}]",
                        "[{\"name\": \"a\", \"position\": [0, 0, 0], \"yaw\": 0}]",
                        "[{\"name\": \"a\", \"position\": [0, 0, 0], \"yaw\": 0, \"pitch\": 91}]",
                        "[{\"name\": \"a\", \"position\": [0, \"1\", 0], \"yaw\": 0, \"pitch\":"
                            + " 0}]",
                        "[{\"name\": \"a\", " + ok + ", \"ticks\": [1, 2]}]",
                        "[{\"name\": \"a\", " + ok + ", \"samples\": 1.5}]",
                        "[{\"name\": \"a\", " + ok + ", \"size\": \"0x10\"}]",
                        "[{\"name\": \"a\", " + ok + ", \"time\": \"dusk\"}]"))
            assertThrows(IllegalArgumentException.class, () -> parse(bad), bad);
    }

    private static String view(String name, double x, double y, double z, double yaw) {
        return "{\"name\": \""
                + name
                + "\", \"position\": ["
                + x
                + ", "
                + y
                + ", "
                + z
                + "], \"yaw\": "
                + yaw
                + ", \"pitch\": 0}";
    }

    @Test
    void nearbyViewsShareAReadAndDistantOnesDoNot() {
        var shots =
                parse(
                        "["
                                + String.join(
                                        ",",
                                        view("a", 0, 0, 0, 0),
                                        view("b", 10, 0, 0, 90),
                                        view("c", 1000, 0, 0, 0),
                                        view("d", 0, 5, -12, 0))
                                + "]");
        var groups = WorldBatch.group(shots);
        assertEquals(2, groups.size());
        assertEquals(
                List.of("a", "b", "d"), groups.get(0).stream().map(WorldBatch.Shot::name).toList());
        WorldView reader = WorldBatch.reader(groups.get(0));
        for (var shot : groups.get(0)) {
            WorldView v = shot.view();
            for (double[] axis :
                    new double[][] {{v.x(), reader.x()}, {v.y(), reader.y()}, {v.z(), reader.z()}})
                assertTrue(Math.abs(axis[0] - axis[1]) + v.distance() <= reader.distance() + 1e-6);
        }
        assertTrue(reader.distance() <= WorldBatch.SHARE * (SETTINGS.distance() + 1));
        assertSame(groups.get(1).getFirst().view(), WorldBatch.reader(groups.get(1)));
    }

    /** A room of stone with glass and a lamp, and a second build far away. */
    private Path world() throws Exception {
        List<String> blocks = new ArrayList<>(WorldRendererTest.box(-6, -1, -6, 6, -1, 6, "stone"));
        blocks.addAll(WorldRendererTest.box(-6, 0, 6, 6, 4, 6, "stone"));
        blocks.addAll(WorldRendererTest.box(-2, 0, 3, 2, 2, 3, "glass"));
        blocks.add("3\t0\t1\tlamp\t15");
        blocks.addAll(WorldRendererTest.box(5000, 0, 8, 5006, 4, 8, "stone"));
        return Files.write(dir.resolve("world.tsv"), blocks);
    }

    private static BufferedImage read(Path file) throws Exception {
        return ImageIO.read(file.toFile());
    }

    private static void assertSamePixels(BufferedImage a, BufferedImage b) {
        assertEquals(a.getWidth(), b.getWidth());
        assertEquals(a.getHeight(), b.getHeight());
        for (int y = 0; y < a.getHeight(); y++)
            for (int x = 0; x < a.getWidth(); x++)
                assertEquals(a.getRGB(x, y), b.getRGB(x, y), "pixel " + x + "," + y);
    }

    /** What the single-view command does with the same source. */
    private BufferedImage single(Path source, WorldView view) throws Exception {
        Path tsv = dir.resolve("single.tsv"), out = dir.resolve("single.png");
        Blocks.read(source, tsv, view);
        WorldRenderer.render(WorldRendererTest.baked(), tsv, view, out, null);
        return read(out);
    }

    @Test
    void matchesSingleRendersAndKeepsGoingPastFailures() throws Exception {
        Path source = world(),
                out = dir.resolve("out"),
                scratch = Files.createDirectories(dir.resolve("scratch"));
        var shots =
                parse(
                        "["
                                + String.join(
                                        ",",
                                        view("front", .5, 1.5, -3, 0),
                                        view("turned", .5, 1.5, -3, 40),
                                        view("side", 4.5, 2, -1, 20),
                                        view("far", 5003.5, 2, 2, 0),
                                        view("empty", -9000, 0, 0, 0))
                                + "]");
        JsonObject result =
                WorldBatch.render(
                        source,
                        shots,
                        out,
                        true,
                        null,
                        scratch,
                        null,
                        states -> WorldRendererTest.baked(),
                        (f, c, w, h, t) -> fail("no effects requested"));
        assertEquals(1, result.get("failed").getAsInt());
        assertEquals(2, result.get("reads").getAsInt());
        var views = result.getAsJsonArray("views");
        assertEquals("empty", views.get(4).getAsJsonObject().get("name").getAsString());
        assertTrue(views.get(4).getAsJsonObject().has("error"));
        for (int i = 0; i < 4; i++) {
            JsonObject entry = views.get(i).getAsJsonObject();
            Path file = out.resolve(shots.get(i).name() + ".png");
            assertEquals(file.toString(), entry.get("path").getAsString());
            assertSamePixels(single(source, shots.get(i).view()), read(file));
        }
        BufferedImage sheet = read(Path.of(result.get("sheet").getAsString()));
        assertEquals(
                out.resolve("contact-sheet.png").toString(), result.get("sheet").getAsString());
        assertTrue(sheet.getWidth() >= 3 * 48 && sheet.getHeight() >= 2 * 30);
        try (var left = Files.list(scratch)) {
            assertEquals(0, left.count(), "scratch files are removed");
        }
    }

    @Test
    void effectViewsReceiveTheirSceneAndTicks() throws Exception {
        Path source = world(),
                out = dir.resolve("out"),
                scratch = Files.createDirectories(dir.resolve("scratch"));
        var shots =
                parse(
                        "["
                                + view("plain", .5, 1.5, -3, 0)
                                + ","
                                + view("graded", .5, 1.5, -3, 0)
                                        .replace(
                                                "}",
                                                ", \"effects\": \"demo:grade\", \"ticks\": [0, 4]}")
                                + "]");
        List<String> calls = new ArrayList<>();
        JsonObject result =
                WorldBatch.render(
                        source,
                        shots,
                        out,
                        false,
                        null,
                        scratch,
                        null,
                        states -> WorldRendererTest.baked(),
                        (folder, chain, w, h, ticks) -> {
                            assertEquals(48 * 30 * 4, Files.size(folder.resolve("input.rgba")));
                            assertEquals(48 * 30 * 4, Files.size(folder.resolve("input.depth")));
                            for (int tick : ticks)
                                ImageIO.write(
                                        new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB),
                                        "png",
                                        folder.resolve(tick + ".png").toFile());
                            calls.add(chain + " " + ticks);
                            JsonObject info = new JsonObject();
                            info.addProperty("effects", chain);
                            return info;
                        });
        assertEquals(List.of("demo:grade [0, 4]"), calls);
        assertEquals(0, result.get("failed").getAsInt());
        assertFalse(result.has("sheet"));
        JsonObject graded = result.getAsJsonArray("views").get(1).getAsJsonObject();
        assertEquals("demo:grade", graded.get("effects").getAsString());
        assertNotEquals(48, graded.get("width").getAsInt(), "two ticks make a labelled sheet");
        assertFalse(result.getAsJsonArray("views").get(0).getAsJsonObject().has("effects"));
    }

    @Test
    void refusesOutputInsideTheInput() throws Exception {
        Path source = Files.createDirectories(dir.resolve("world"));
        var shots = parse("[" + view("a", 0, 0, 0, 0) + "]");
        assertThrows(
                java.io.IOException.class,
                () ->
                        WorldBatch.render(
                                source,
                                shots,
                                source.resolve("renders"),
                                false,
                                null,
                                dir,
                                null,
                                states -> WorldRendererTest.baked(),
                                (f, c, w, h, t) -> null));
    }
}
