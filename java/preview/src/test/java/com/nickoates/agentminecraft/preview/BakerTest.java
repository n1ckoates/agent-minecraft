package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import javax.imageio.ImageIO;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Uses a tiny made-up client, so it needs no Mojang files. */
class BakerTest {
    private static final String FACES =
            "\"faces\":{\"down\":{\"texture\":\"#all\"},\"up\":{\"texture\":\"#all\"},\"north\":{\"texture\":\"#all\"},"
            + "\"south\":{\"texture\":\"#all\"},\"west\":{\"texture\":\"#all\"},\"east\":{\"texture\":\"#all\",\"cullface\":\"east\"}}";

    @TempDir
    Path dir;

    private Baked bake(String... states) throws Exception {
        BufferedImage grey = new BufferedImage(2, 4, BufferedImage.TYPE_BYTE_GRAY);
        grey.getRaster().setSample(0, 0, 0, 100);
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        ImageIO.write(grey, "png", png);
        Path jar = dir.resolve("client.jar");
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            put(zip, "textures/block/a.png", png.toByteArray());
            put(zip, "textures/block/a.png.mcmeta", "{\"animation\":{}}");
            put(zip, "models/block/cube.json", "{\"elements\":[{\"from\":[0,0,0],\"to\":[16,16,16]," + FACES + "}]}");
            put(zip, "models/block/half.json", "{\"textures\":{\"all\":\"block/a\"},\"elements\":[{\"from\":[0,0,0],\"to\":[16,8,16],"
                    + FACES + "}]}");
            put(zip, "models/block/full.json", "{\"parent\":\"block/cube\",\"textures\":{\"all\":\"block/a\"}}");
            put(zip, "blockstates/full.json", "{\"variants\":{\"\":[{\"model\":\"block/full\",\"weight\":3},"
                    + "{\"model\":\"block/full\",\"y\":90}]}}");
            put(zip, "blockstates/test_slab.json", "{\"variants\":{\"type=top\":{\"model\":\"block/half\",\"x\":180},"
                    + "\"type=bottom\":{\"model\":\"block/half\",\"y\":90}}}");
            put(zip, "blockstates/multi.json", "{\"multipart\":[{\"when\":{\"a\":\"1|2\"},\"apply\":{\"model\":\"block/half\"}},"
                    + "{\"when\":{\"OR\":[{\"b\":true},{\"a\":\"2\"}]},\"apply\":{\"model\":\"block/full\"}}]}");
        }
        try (Assets assets = new Assets(jar, null)) {
            return Baker.bake(assets, List.of(states));
        }
    }

    private static void put(ZipOutputStream zip, String path, String text) throws Exception {
        put(zip, path, text.getBytes(StandardCharsets.UTF_8));
    }

    private static void put(ZipOutputStream zip, String path, byte[] data) throws Exception {
        zip.putNextEntry(new ZipEntry("assets/minecraft/" + path));
        zip.write(data);
    }

    @Test
    void inheritsModelsAndKeepsWeights() throws Exception {
        Baked baked = bake("minecraft:full", "full");
        Baked.State state = baked.states().get("minecraft:full");
        assertEquals(1, state.opaque());
        assertEquals(63, state.block());
        assertEquals(List.of(3, 1), state.parts().get(0).stream().map(Baked.Choice::weight).toList());
        assertEquals(state.name(), baked.states().get("full").name());
    }

    @Test
    void readsGreyscaleWithoutGammaAndCropsAnimation() throws Exception {
        Baked.Texture texture = bake("full").textures().get(0);
        assertEquals(2, texture.h());
        assertEquals(100, texture.rgba()[0]);
        assertEquals(16, texture.rgba().length);
    }

    @Test
    void rotatesGeometryCullingAndCoverage() throws Exception {
        Baked baked = bake("test_slab[type=bottom]", "test_slab[type=top]");
        Baked.State bottom = baked.states().get("test_slab[type=bottom]");
        assertEquals(1, bottom.block());
        assertEquals(2, baked.states().get("test_slab[type=top]").block());
        List<Baked.Quad> quads = baked.models().get(bottom.parts().get(0).get(0).model());
        Baked.Quad culled = quads.stream().filter(q -> q.cull() >= 0).findFirst().orElseThrow();
        assertEquals(3, culled.cull()); // east turned a quarter clockwise is south
        assertEquals(3, culled.facing());
    }

    @Test
    void selectsMultipartAndFluids() throws Exception {
        Baked baked = bake("multi[a=1,b=false]", "multi[a=2,b=false]", "multi[a=0,b=false,waterlogged=true]", "air");
        assertEquals(6, quads(baked, "multi[a=1,b=false]"));
        assertEquals(12, quads(baked, "multi[a=2,b=false]"));
        Baked.State wet = baked.states().get("multi[a=0,b=false,waterlogged=true]");
        assertTrue(wet.parts().isEmpty());
        assertEquals(1, wet.fluid());
        assertEquals(7, baked.models().get(wet.open()).size());
        assertEquals(-1, baked.states().get("air").open());
    }

    private static int quads(Baked baked, String state) {
        return baked.states().get(state).parts().stream().mapToInt(p -> baked.models().get(p.get(0).model()).size()).sum();
    }
}
