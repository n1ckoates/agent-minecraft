package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WorldRendererTest {
    @TempDir Path dir;

    private static Baked.V v(float x, float y, float z) { return new Baked.V(x, y, z); }

    private static Baked.Quad face(Baked.V p, Baked.V eu, Baked.V ev, Baked.V n, int tex, int cull, int facing) {
        return new Baked.Quad(p, eu, ev, n, 0, 0, 1, 0, 0, 1, v(1, 1, 1), 1, tex, cull, 0, 1, 0, facing);
    }

    private static List<Baked.Quad> cube(int tex) {
        return List.of(
                face(v(0, 0, 0), v(1, 0, 0), v(0, 0, 1), v(0, -1, 0), tex, 0, 0),
                face(v(0, 1, 0), v(1, 0, 0), v(0, 0, 1), v(0, 1, 0), tex, 1, 1),
                face(v(0, 0, 0), v(1, 0, 0), v(0, 1, 0), v(0, 0, -1), tex, 2, 2),
                face(v(0, 0, 1), v(1, 0, 0), v(0, 1, 0), v(0, 0, 1), tex, 3, 3),
                face(v(0, 0, 0), v(0, 0, 1), v(0, 1, 0), v(-1, 0, 0), tex, 4, 4),
                face(v(1, 0, 0), v(0, 0, 1), v(0, 1, 0), v(1, 0, 0), tex, 5, 5));
    }

    private static Baked.State state(int name, boolean solid, int emit, boolean same, int model) {
        return new Baked.State(name, solid ? 1 : 0, solid ? 63 : 0, 0, same ? 1 : 0, emit, 0, -1, -1, List.of(List.of(new Baked.Choice(1, model))));
    }

    private static Baked.Texture texture(boolean partial, int r, int g, int b, int a) {
        return new Baked.Texture(1, 1, partial, new byte[] {(byte) r, (byte) g, (byte) b, (byte) a});
    }

    /** Red stone, a white lamp and half-transparent blue glass. */
    static Baked baked() {
        Map<String, Baked.State> states = new LinkedHashMap<>();
        states.put("stone", state(0, true, 0, false, 0));
        states.put("lamp", state(1, true, 15, false, 1));
        states.put("glass", state(2, false, 0, true, 2));
        return new Baked(List.of(texture(false, 255, 0, 0, 255), texture(false, 255, 255, 255, 255), texture(true, 0, 0, 255, 128)),
                List.of(cube(0), cube(1), cube(2)), states);
    }

    private static WorldView view(double x, double y, double z, boolean night, boolean fullbright, double distance) {
        return new WorldView(x, y, z, 0, 0, 32, 20, 70, 1, night, 1, fullbright, distance);
    }

    static List<String> box(int x0, int y0, int z0, int x1, int y1, int z1, String state) {
        List<String> lines = new ArrayList<>();
        for (int x = x0; x <= x1; x++) for (int y = y0; y <= y1; y++) for (int z = z0; z <= z1; z++)
            lines.add(x + "\t" + y + "\t" + z + "\t" + state + "\t0");
        return lines;
    }

    /** The middle pixel, looking along +z. */
    private int centre(List<String> blocks, WorldView view) throws Exception {
        Path in = Files.write(dir.resolve("blocks.tsv"), blocks), out = dir.resolve("out.png");
        WorldRenderer.render(baked(), in, view, out, null);
        var image = ImageIO.read(out.toFile());
        assertEquals(view.width(), image.getWidth());
        assertEquals(view.height(), image.getHeight());
        return image.getRGB(view.width() / 2, view.height() / 2) & 0xFFFFFF;
    }

    private static int channel(int rgb, int shift) { return rgb >> shift & 255; }

    @Test
    void drawsTheNearestFaceFarFromTheOrigin() throws Exception {
        int far = 20_000_000;
        assertEquals(0xFF0000, centre(box(far - 4, -4, 5, far + 4, 4, 5, "stone"), view(far + .5, .5, .5, false, true, 64)));
    }

    @Test
    void blendsGlassOnceAcrossAdjoiningPanes() throws Exception {
        List<String> blocks = box(-4, -4, 8, 4, 4, 8, "stone");
        blocks.addAll(box(-4, -4, 4, 4, 4, 5, "glass"));
        int rgb = centre(blocks, view(.5, .5, .5, false, true, 64));
        assertEquals(127, channel(rgb, 16), 1);
        assertEquals(128, channel(rgb, 0), 1);
    }

    @Test
    void lampsLightASealedRoomAndDaylightDoesNot() throws Exception {
        List<String> room = box(-5, -5, -5, 5, 5, 5, "stone");
        room.removeIf(line -> {
            String[] f = line.split("\t");
            return Math.abs(Integer.parseInt(f[0])) < 5 && Math.abs(Integer.parseInt(f[1])) < 5 && Math.abs(Integer.parseInt(f[2])) < 5;
        });
        WorldView inside = view(.5, .5, .5, false, false, 64);
        int dark = channel(centre(room, inside), 16);
        room.add("3\t0\t2\tlamp\t15");
        int lit = channel(centre(room, inside), 16);
        assertTrue(dark < 50, "dark room was " + dark);
        assertTrue(lit > 180, "lit room was " + lit);
    }

    @Test
    void writesBottomUpColourAndReverseDepth() throws Exception {
        Path in = Files.write(dir.resolve("blocks.tsv"), box(-9, -9, 5, 9, 0, 5, "stone")), out = dir.resolve("out.png"), base = dir.resolve("estate");
        WorldRenderer.render(baked(), in, view(.5, 1, .5, false, true, 64), out, base);
        byte[] rgba = Files.readAllBytes(dir.resolve("estate.rgba"));
        ByteBuffer depth = ByteBuffer.wrap(Files.readAllBytes(dir.resolve("estate.depth"))).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(32 * 20 * 4, rgba.length);
        assertEquals(32 * 20 * 4, depth.capacity());
        assertArrayEquals(new byte[] {-1, 0, 0, -1}, java.util.Arrays.copyOf(rgba, 4));  // the wall is below the eye
        assertEquals(.05f / 4.5f, depth.getFloat(0), 1e-6f);
        assertEquals(0, depth.getFloat(32 * 19 * 4));
        assertNotEquals(0, rgba[32 * 19 * 4 + 2]);
    }

    @Test
    void reportsUnusableInput() {
        WorldView view = view(0, 0, 0, true, false, 64);
        assertTrue(assertThrows(IOException.class, () -> centre(List.of("0\t0\t0\tstone\t0", "0\t0\tstone"), view)).getMessage().contains(":2:"));
        assertTrue(assertThrows(IOException.class, () -> centre(List.of("0\t0\t0\tmissing\t0"), view)).getMessage().contains("missing"));
        assertThrows(IOException.class, () -> centre(List.of("900\t0\t0\tstone\t0"), view));
    }
}
