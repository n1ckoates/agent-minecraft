package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

import javax.imageio.ImageIO;

/** Uses a tiny made-up pack over an empty client, so no game assets are needed. */
class ItemRendererTest {
    private static final int RED = 0xffff0000, GREEN = 0xff00ff00, BLUE = 0xff0000ff;
    @TempDir Path dir;
    private Assets assets;

    @BeforeEach
    void pack() throws IOException {
        Path client = dir.resolve("client.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(client))) {
            zip.putNextEntry(new ZipEntry("empty"));
        }
        for (var c : Map.of("red", RED, "green", GREEN, "blue", BLUE, "glass", 0x80ff0000).entrySet())
            texture(c.getKey(), 16, 16, c.getValue());
        for (String c : List.of("red", "green", "blue", "glass")) cube(c);
        json("models/flat", "{'parent':'builtin/generated','textures':{'layer0':'t:red'}}");
        assets = new Assets(client, dir.resolve("pack"));
    }

    @AfterEach
    void close() throws IOException {
        assets.close();
    }

    private void json(String path, String text) throws IOException {
        Path file = dir.resolve("pack/assets/t/" + path + ".json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, text.replace('\'', '"'));
    }

    private void texture(String name, int w, int h, int argb) throws IOException {
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < w * h; i++) image.setRGB(i % w, i / w, argb);
        Path file = dir.resolve("pack/assets/t/textures/" + name + ".png");
        Files.createDirectories(file.getParent());
        ImageIO.write(image, "png", file.toFile());
    }

    private void cube(String name) throws IOException {
        var faces = new StringJoiner(",");
        for (String f : List.of("up", "down", "north", "south", "east", "west"))
            faces.add("'" + f + "':{'texture':'#all','tintindex':0}");
        json(
                "models/" + name,
                "{'textures':{'all':'t:" + name + "'},'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{" + faces + "}}]}");
    }

    private static String model(String name) {
        return "{'type':'minecraft:model','model':'t:" + name + "'}";
    }

    /** The colour channel that dominates the middle of the image. */
    private char middle(String id, boolean raw, String view, double cooldown, boolean flag) throws Exception {
        var image = ItemRenderer.render(assets, id, raw, view, 64, 64, ItemRenderer.AUTO, ItemRenderer.AUTO, cooldown, flag);
        int c = image.getRGB(32, 32), r = c >> 16 & 255, g = c >> 8 & 255, b = c & 255;
        return r > 2 * Math.max(g, b) ? 'r' : g > 2 * Math.max(r, b) ? 'g' : b > 2 * Math.max(r, g) ? 'b' : '?';
    }

    private static int[] rgb(int c) {
        return new int[] {c >> 16 & 255, c >> 8 & 255, c & 255};
    }

    @Test
    void selectsByContextFlagAndCooldown() throws Exception {
        json(
                "items/state",
                "{'model':{'type':'select','property':'display_context','cases':[{'when':['gui','fixed'],'model':"
                        + model("blue")
                        + "}],'fallback':{'type':'minecraft:condition','property':'minecraft:custom_model_data','on_true':"
                        + model("green")
                        + ",'on_false':{'type':'range_dispatch','property':'cooldown','fallback':"
                        + model("red")
                        + ",'entries':[{'threshold':0.6,'model':"
                        + model("green")
                        + "},{'threshold':0.1,'model':"
                        + model("blue")
                        + "}]}}}}");
        assertEquals('b', middle("t:state", false, "gui", 0, true));
        assertEquals('r', middle("t:state", false, "turntable", 0, false));
        assertEquals('g', middle("t:state", false, "turntable", 0, true));
        assertEquals('b', middle("t:state", false, "turntable", .1, false));
        assertEquals('b', middle("t:state", false, "turntable", .59, false));
        assertEquals('g', middle("t:state", false, "turntable", .6, false));
        assertEquals('g', middle("t:state", false, "turntable", 1, false));
    }

    @Test
    void childTextureOverridesParent() throws Exception {
        json("models/child", "{'parent':'t:red','textures':{'all':{'sprite':'t:blue'}}}");
        assertEquals('b', middle("t:child", true, "turntable", 0, false));
    }

    @Test
    void tintsAndMissingTextures() throws Exception {
        texture("white", 16, 16, -1);
        cube("white");
        json("items/tinted", "{'model':{'type':'model','model':'t:white','tints':[{'type':'constant','value':255}]}}");
        assertEquals('b', middle("t:tinted", false, "turntable", 0, false));
        json("models/broken", "{'parent':'t:red','textures':{'all':'t:nowhere'}}");
        var image = ItemRenderer.render(assets, "t:broken", true, "gui", 180, 180, 0, 0, 0, false);
        Set<Integer> seen = new HashSet<>();
        for (int i = 0; i < 180 * 180; i++) seen.add(image.getRGB(i % 180, i / 180));
        assertTrue(seen.stream().map(ItemRendererTest::rgb).anyMatch(c -> c[0] > 90 && c[1] == 0 && c[2] > 90));
    }

    @Test
    void facesHaveTheRightOrientation() throws Exception {
        json(
                "models/sides",
                "{'textures':{'r':'t:red','g':'t:green','b':'t:blue'},'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{"
                        + "'south':{'texture':'#r'},'east':{'texture':'g'},'up':{'texture':'#b'}}}]}");
        char[] want = {'r', 'g', 'b'};
        double[][] angles = {{0, 0}, {-90, 0}, {0, 90}};
        for (int i = 0; i < 3; i++) {
            var image = ItemRenderer.render(assets, "t:sides", true, "turntable", 64, 64, angles[i][0], angles[i][1], 0, false);
            int[] c = rgb(image.getRGB(32, 32));
            assertTrue(c["rgb".indexOf(want[i])] > 90 && c[0] + c[1] + c[2] < 260, want[i] + " " + Arrays.toString(c));
        }
        // With no north face the cube is open from behind: back faces are culled.
        int[] c = rgb(ItemRenderer.render(assets, "t:sides", true, "turntable", 64, 64, 180, 0, 0, false).getRGB(32, 32));
        assertTrue(Math.abs(c[0] - c[1]) < 20 && Math.abs(c[1] - c[2]) < 20, Arrays.toString(c));
    }

    @Test
    void generatedSpriteIsExtrudedAndCutOut() throws Exception {
        var image = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < 16; y++) for (int x = 0; x < 8; x++) image.setRGB(x, y, RED);
        ImageIO.write(image, "png", dir.resolve("pack/assets/t/textures/red.png").toFile());
        var gui = ItemRenderer.render(assets, "t:flat", true, "gui", 200, 200, 0, 0, 0, false);
        assertTrue(rgb(gui.getRGB(60, 100))[0] > 200 && rgb(gui.getRGB(60, 100))[1] == 0);
        assertArrayEquals(new int[] {139, 139, 139}, rgb(gui.getRGB(140, 100)));
        // Edge on, only the one-pixel-deep side remains.
        int red = 0;
        var edge = ItemRenderer.render(assets, "t:flat", true, "turntable", 200, 200, -90, 0, 0, false);
        for (int x = 0; x < 200; x++) if (rgb(edge.getRGB(x, 100))[1] == 0) red++;
        assertTrue(red > 5 && red < 20, "edge is " + red + " pixels");
    }

    @Test
    void translucentTexelsBlend() throws Exception {
        int[] glass = rgb(ItemRenderer.render(assets, "t:glass", true, "turntable", 64, 64, 0, 0, 0, false).getRGB(32, 32));
        assertTrue(glass[0] > glass[1] + 30 && glass[1] > 30, Arrays.toString(glass));
    }

    @Test
    void animatedTextureUsesItsFirstFrame() throws Exception {
        var image = new BufferedImage(16, 32, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < 512; i++) image.setRGB(i % 16, i / 16, i < 256 ? RED : GREEN);
        ImageIO.write(image, "png", dir.resolve("pack/assets/t/textures/red.png").toFile());
        Files.writeString(
                dir.resolve("pack/assets/t/textures/red.png.mcmeta"), "{\"animation\":{\"frames\":[{\"index\":1},0]}}");
        assertEquals('g', middle("t:red", true, "turntable", 0, false));
    }

    @Test
    void everyViewDrawsTheSubject() throws Exception {
        for (String view : ItemRenderer.VIEWS) {
            var image = ItemRenderer.render(assets, "t:green", true, view, 160, 90, ItemRenderer.AUTO, ItemRenderer.AUTO, 0, false);
            assertEquals(160, image.getWidth());
            assertEquals(90, image.getHeight());
            int green = 0;
            for (int i = 0; i < 160 * 90; i++) {
                int[] c = rgb(image.getRGB(i % 160, i / 160));
                if (c[1] > 80 && c[0] < 20 && c[2] < 20) green++;
            }
            assertTrue(green > 100, view + " shows " + green + " pixels");
        }
    }

    @Test
    void failuresSayWhy() throws Exception {
        json("items/odd", "{'model':{'type':'special','base':'t:red','model':{'type':'minecraft:banner','color':'red'}}}");
        assertTrue(failure(UnsupportedOperationException.class, "t:odd", false, "gui").contains("banner"));
        json("items/unknown", "{'model':{'type':'condition','property':'x:y','on_true':{},'on_false':{}}}");
        assertTrue(failure(UnsupportedOperationException.class, "t:unknown", false, "gui").contains("x:y"));
        assertTrue(failure(FileNotFoundException.class, "t:red", false, "gui").contains("raw model"));
        assertTrue(failure(FileNotFoundException.class, "t:none", true, "gui").contains("t:none"));
        json("models/loop", "{'parent':'t:loop'}");
        assertTrue(failure(IOException.class, "t:loop", true, "gui").contains("loop"));
        json("models/bare", "{}");
        assertTrue(failure(UnsupportedOperationException.class, "t:bare", true, "gui").contains("nothing to draw"));
        assertTrue(failure(IllegalArgumentException.class, "t:red", true, "sideways").contains("sideways"));
    }

    private <T extends Exception> String failure(Class<T> type, String id, boolean raw, String view) {
        return assertThrows(type, () -> ItemRenderer.render(assets, id, raw, view, 64, 64, 0, 0, 0, false)).getMessage();
    }
}
