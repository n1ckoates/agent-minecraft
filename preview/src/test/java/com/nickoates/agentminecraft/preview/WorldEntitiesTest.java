package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import com.nickoates.agentminecraft.preview.WorldEntities.Display;
import com.nickoates.agentminecraft.preview.WorldEntities.Entity;
import com.nickoates.agentminecraft.preview.WorldEntities.Frame;
import com.nickoates.agentminecraft.preview.WorldEntities.Painting;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.TagParser;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import javax.imageio.ImageIO;

/** Saved entities from small made-up structures, regions and packs; no game assets are needed. */
class WorldEntitiesTest {
    @TempDir Path dir;

    private static final WorldView NEAR = view(0, 64, 0, 0, 0, false);

    private static WorldView view(
            double x, double y, double z, double yaw, double pitch, boolean night) {
        return new WorldView(x, y, z, yaw, pitch, 32, 20, 70, 1, night, 1, false, 32);
    }

    private static CompoundTag snbt(String text) throws Exception {
        return TagParser.parseCompoundFully(text);
    }

    private static final String BLOCK_DISPLAY =
            """
            {id:"minecraft:block_display",Pos:[9d,9d,9d],Rotation:[90f,0f],billboard:"fixed",
             block_state:{Name:"minecraft:oak_stairs",Properties:{half:"top",facing:"east"}},
             brightness:{block:12,sky:3},
             transformation:{translation:[1f,2f,3f],left_rotation:{angle:1.5707964f,axis:[0f,1f,0f]},
                             scale:[2f,2f,2f],right_rotation:[0f,0f,0f,1f]}}\
            """;

    @Test
    void readsDisplaysPaintingsAndFramesFromAStructure() throws Exception {
        Path file = dir.resolve("room.nbt");
        NbtIo.writeCompressed(
                snbt(
                        """
                        {entities:[
                          {pos:[1.5d,2d,3.5d],nbt:%s},
                          {pos:[4d,5d,6d],nbt:{id:"minecraft:item_display",Pos:[0d,0d,0d],Rotation:[0f,0f],item_display:"fixed",
                            item:{id:"minecraft:flint",count:1,components:{"minecraft:item_model":"demo:camera",
                                  "minecraft:custom_model_data":{flags:[1b]}}},
                            transformation:[1f,0f,0f,0.5f, 0f,1f,0f,0f, 0f,0f,1f,0f, 0f,0f,0f,1f]}},
                          {pos:[0d,1d,0.03125d],nbt:{id:"minecraft:painting",variant:"minecraft:sunset",facing:0b}},
                          {pos:[2d,1d,2d],nbt:{id:"minecraft:glow_item_frame",Facing:1b,ItemRotation:3b,Invisible:1b,
                            Item:{id:"minecraft:filled_map",count:1}}},
                          {pos:[2d,1d,2d],nbt:{id:"minecraft:block_display",block_state:"minecraft:air"}},
                          {pos:[3d,1d,3d],nbt:{id:"minecraft:armor_stand"}},
                          {pos:[300d,1d,3d],nbt:{id:"minecraft:painting",variant:"minecraft:far",facing:2b}}
                        ],blocks:[],palette:[]}\
                        """
                                .formatted(BLOCK_DISPLAY)),
                file);

        List<Entity> found = WorldEntities.read(file, view(0, 2, 0, 0, 0, false));
        assertEquals(
                4,
                found.size(),
                "air displays, armour stands and distant entities are left out: " + found);

        Display block = (Display) found.get(0);
        assertEquals("minecraft:oak_stairs[facing=east,half=top]", block.blockState());
        assertEquals(1.5, block.x());
        assertEquals(3.5, block.z());
        assertEquals(90f, block.yaw());
        assertEquals(12 | 3 << 4, block.light());
        // Translation, then a quarter turn about y, then scale 2: local +x lands on -z.
        double[] p = ItemModels.apply(block.transformation(), 1, 0, 0);
        assertArrayEquals(new double[] {1, 2, 1}, p, 1e-6);

        Display item = (Display) found.get(1);
        assertEquals(new WorldEntities.Item("demo:camera", true), item.item());
        assertEquals("fixed", item.context());
        assertEquals(-1, item.light());
        assertEquals(.5, item.transformation()[3], 1e-6, "sixteen numbers are row-major");

        Painting painting = (Painting) found.get(2);
        assertEquals(3, painting.facing(), "2D facing 0 is south");
        Frame frame = (Frame) found.get(3);
        assertEquals(1, frame.facing());
        assertEquals(3, frame.rotation());
        assertTrue(frame.invisible() && frame.glow());
        assertEquals(
                List.of("minecraft:oak_stairs[facing=east,half=top]"),
                WorldEntities.blockStates(found),
                "invisible frames need no frame model");
        assertEquals("minecraft:glow_item_frame[map=true]", WorldEntities.frameState(frame));
    }

    @Test
    void findsEntityRegionsBesideBlockRegions() throws Exception {
        Path dimension = dir.resolve("world/dimensions/minecraft/overworld");
        Files.createDirectories(dimension.resolve("region"));
        Path entities = Files.createDirectories(dimension.resolve("entities"));
        Files.write(dimension.resolve("region/r.-1.0.mca"), new byte[8192]);
        region(
                entities.resolve("r.-1.0.mca"),
                -1,
                0,
                snbt(
                        """
                        {Entities:[%s,{id:"minecraft:item_display",Pos:[-20d,66d,5d],
                          Passengers:[{id:"minecraft:block_display",Pos:[-20d,67d,5d],block_state:{Name:"minecraft:stone"}}],
                          item:{id:"minecraft:stick",count:1}}]}\
                        """
                                .formatted(BLOCK_DISPLAY.replace("[9d,9d,9d]", "[-10d,64d,3d]"))));
        WorldView camera = view(-12, 65, 4, 0, 0, false);

        for (Path source :
                List.of(
                        dir.resolve("world"),
                        dimension,
                        dimension.resolve("region"),
                        dimension.resolve("region/r.-1.0.mca"))) {
            List<Entity> found = WorldEntities.read(source, camera);
            assertEquals(3, found.size(), source.toString());
            assertEquals(-10, found.getFirst().x(), "world coordinates come from Pos");
            assertTrue(
                    found.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof Display d
                                                    && "minecraft:stone".equals(d.blockState())),
                    "passengers are read too");
        }
        assertEquals(
                List.of(),
                WorldEntities.read(
                        dimension.resolve("region/r.-1.0.mca"), view(5000, 65, 4, 0, 0, false)));
    }

    /** One chunk, zlib-compressed, in the region's first sector after the headers. */
    private static void region(Path file, int cx, int cz, CompoundTag chunk) throws IOException {
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            NbtIo.write(chunk, out);
        }
        byte[] data = bytes.toByteArray();
        try (var raf = new RandomAccessFile(file.toFile(), "rw")) {
            int sectors = (data.length + 5 + 4095) / 4096;
            raf.seek(4L * ((cx & 31) + 32 * (cz & 31)));
            raf.writeInt(2 << 8 | sectors);
            raf.seek(8192);
            raf.writeInt(data.length + 1);
            raf.writeByte(2);
            raf.write(data);
            raf.setLength(8192 + sectors * 4096L);
        }
    }

    // ---------------------------------------------------------------- posing and drawing

    private static Baked.Quad face(Baked.V p, Baked.V eu, Baked.V ev, Baked.V n, int facing) {
        return new Baked.Quad(
                p, eu, ev, n, 0, 0, 1, 0, 0, 1, new Baked.V(1, 1, 1), 1, 0, -1, 0, 1, 0, facing);
    }

    private static Baked.V v(float x, float y, float z) {
        return new Baked.V(x, y, z);
    }

    /** One white cube state, "cube", plus a white "floor". */
    private static Baked cube() {
        List<Baked.Quad> quads =
                List.of(
                        face(v(0, 0, 0), v(1, 0, 0), v(0, 0, 1), v(0, -1, 0), 0),
                                face(v(0, 1, 0), v(1, 0, 0), v(0, 0, 1), v(0, 1, 0), 1),
                        face(v(0, 0, 0), v(1, 0, 0), v(0, 1, 0), v(0, 0, -1), 2),
                                face(v(0, 0, 1), v(1, 0, 0), v(0, 1, 0), v(0, 0, 1), 3),
                        face(v(0, 0, 0), v(0, 0, 1), v(0, 1, 0), v(-1, 0, 0), 4),
                                face(v(1, 0, 0), v(0, 0, 1), v(0, 1, 0), v(1, 0, 0), 5));
        Map<String, Baked.State> states = new LinkedHashMap<>();
        states.put(
                "cube",
                new Baked.State(
                        0, 1, 63, 0, 0, 0, 0, -1, -1, List.of(List.of(new Baked.Choice(1, 0)))));
        return new Baked(
                List.of(new Baked.Texture(1, 1, false, new byte[] {-1, -1, -1, -1})),
                List.of(quads),
                states);
    }

    private static Display cubeDisplay(
            double x, double y, double z, float yaw, double[] transformation, int light) {
        return new Display(x, y, z, yaw, 0, "fixed", transformation, light, "cube", null, "none");
    }

    private WorldRendererTracer tracer(WorldEntityBaker.Scene scene, String tsv, WorldView view)
            throws IOException {
        Path blocks = Files.writeString(dir.resolve("blocks.tsv"), tsv);
        return new WorldRendererTracer(
                WorldRendererScene.load(scene.baked(), blocks, view, scene.props()), view);
    }

    @Test
    void drawsAScaledTurnedBlockDisplayWhereTheClientWould() throws Exception {
        // Half a block, turned a quarter to face west: the local 0..0.5 x span runs along +z from
        // the anchor.
        double[] half = ItemModels.scale(.5, .5, .5);
        WorldEntityBaker.Scene scene =
                WorldEntityBaker.bake(
                        null, cube(), List.of(cubeDisplay(10.25, 64, 10, 90, half, -1)), NEAR);
        assertEquals(1, scene.props().size());
        assertEquals(new WorldEntityBaker.Prop(1, 10, 64, 10), scene.props().getFirst());
        assertEquals(2, scene.baked().models().size(), "entity models follow the block models");

        WorldView eye = view(10, 64.25, 4, 0, 0, false); // looking +z
        WorldRendererTracer t = tracer(scene, "20\t64\t20\tcube\t0\n", eye);
        t.trace(0, 0, 1);
        assertEquals(
                6,
                t.distance,
                1e-3,
                "Ry(-90) puts local x on -x, so the cube spans x 9.75..10.25, z 10..10.5");
        t.trace((float) (.5 / Math.hypot(.5, 6)), 0, (float) (6 / Math.hypot(.5, 6)));
        assertEquals(0, t.distance, "nothing at x 10.5");

        WorldRendererTracer above =
                tracer(scene, "20\t64\t20\tcube\t0\n", view(10, 64.75, 4, 0, 0, false));
        above.trace(0, 0, 1);
        assertEquals(0, above.distance, "only half a block high");
    }

    @Test
    void displaysWithoutBlocksStillMakeAScene() throws Exception {
        WorldEntityBaker.Scene scene =
                WorldEntityBaker.bake(
                        null,
                        cube(),
                        List.of(cubeDisplay(-3000.5, 70, 2, 0, ItemModels.identity(), -1)),
                        NEAR);
        WorldRendererTracer t = tracer(scene, "", view(-3000, 70.5, -1, 0, 0, false));
        t.trace(0, 0, 1);
        assertEquals(3, t.distance, 1e-3);
    }

    @Test
    void batchAndSingleRenderAnEntityOnlySaveIdentically() throws Exception {
        Path file = dir.resolve("flat.nbt");
        NbtIo.writeCompressed(
                snbt(
                        """
                        {size:[1,1,1],blocks:[],palette:[],entities:[{pos:[0.5d,0.5d,0.5d],
                            nbt:{id:"minecraft:item_display",item:{id:"t:flat",count:1}}}]}
                        """),
                file);
        var camera = view(.5, .5, -2, 0, 0, false);
        var tsv = dir.resolve("blank.tsv");
        try (var assets = pack()) {
            var states = Blocks.read(file, tsv, camera);
            assertTrue(states.isEmpty());
            var one = WorldEntityBaker.load(assets, file, states, camera);
            assertEquals(1, one.props().size());
            Path png = dir.resolve("one.png");
            WorldRenderer.render(
                    WorldRendererScene.load(one.baked(), tsv, camera, one.props()),
                    camera,
                    png,
                    null);
            var shot = new WorldBatch.Shot("same", camera, null, List.of());
            var report =
                    WorldBatch.render(
                            file,
                            List.of(shot),
                            dir.resolve("out"),
                            false,
                            null,
                            dir,
                            assets,
                            ids -> Baker.bake(assets, ids),
                            (f, c, w, h, t) -> fail());
            assertEquals(0, report.get("failed").getAsInt());
            assertEquals(-1, Files.mismatch(png, dir.resolve("out/same.png")));
        }
    }

    @Test
    void brightnessOverridesTheLightWhereADisplayStands() throws Exception {
        WorldView night = view(.5, 64.5, -3, 0, 0, true);
        float[] red = new float[2];
        for (int i = 0; i < 2; i++) {
            WorldEntityBaker.Scene scene =
                    WorldEntityBaker.bake(
                            null,
                            cube(),
                            List.of(
                                    cubeDisplay(
                                            0, 64, 0, 0, ItemModels.identity(), i == 0 ? -1 : 15)),
                            NEAR);
            WorldRendererTracer t = tracer(scene, "", night);
            t.trace(0, 0, 1);
            assertEquals(3, t.distance, 1e-3);
            red[i] = t.red;
        }
        assertTrue(
                red[1] > red[0] + .3f,
                "full block light outshines the night sky: " + red[0] + " vs " + red[1]);
    }

    // ---------------------------------------------------------------- items and paintings from a
    // pack

    private Assets pack() throws IOException {
        Path client = dir.resolve("client.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(client))) {
            zip.putNextEntry(new ZipEntry("empty"));
        }
        texture("t", "red", 16, 16, 0xffff0000);
        texture("minecraft", "painting/back", 16, 16, 0xff808080);
        texture("minecraft", "painting/wide", 32, 16, 0xff00ff00);
        json("models/flat", "{'parent':'builtin/generated','textures':{'layer0':'t:red'}}");
        json("items/flat", "{'model':{'type':'model','model':'t:flat'}}");
        return new Assets(client, dir.resolve("pack"));
    }

    private void json(String path, String text) throws IOException {
        Path file = dir.resolve("pack/assets/t/" + path + ".json");
        Files.createDirectories(file.getParent());
        Files.writeString(file, text.replace('\'', '"'));
    }

    private void texture(String namespace, String name, int w, int h, int argb) throws IOException {
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < w * h; i++) image.setRGB(i % w, i / w, argb);
        Path file = dir.resolve("pack/assets/" + namespace + "/textures/" + name + ".png");
        Files.createDirectories(file.getParent());
        ImageIO.write(image, "png", file.toFile());
    }

    /** Low and high corners over every quad of a model. */
    private static double[][] extent(List<Baked.Quad> quads) {
        double[][] b = {{1e9, 1e9, 1e9}, {-1e9, -1e9, -1e9}};
        for (Baked.Quad q : quads)
            for (Baked.V c :
                    List.of(
                            q.p(),
                            q.p().add(q.eu()),
                            q.p().add(q.ev()),
                            q.p().add(q.eu()).add(q.ev())))
                for (int k = 0; k < 3; k++) {
                    b[0][k] = Math.min(b[0][k], c.at(k));
                    b[1][k] = Math.max(b[1][k], c.at(k));
                }
        return b;
    }

    @Test
    void sizesPaintingsFromTheirArtAndFacesThemOut() throws Exception {
        try (Assets assets = pack()) {
            // An east-facing painting hung on the wall west of x = 5.
            var scene =
                    WorldEntityBaker.bake(
                            assets,
                            cube(),
                            List.of(new Painting(5.03125, 66.5, 2, "wide", 5)),
                            NEAR);
            var prop = scene.props().getFirst();
            double[][] b = extent(scene.baked().models().get(prop.model()));
            assertArrayEquals(new double[] {5, 66, 1}, add(prop, b[0]), 1e-5);
            assertArrayEquals(new double[] {5.0625, 67, 3}, add(prop, b[1]), 1e-5);
            Baked.Quad front = scene.baked().models().get(prop.model()).getFirst();
            assertArrayEquals(
                    new float[] {1, 0, 0},
                    new float[] {front.n().x(), front.n().y(), front.n().z()},
                    1e-6f);

            WorldRendererTracer t = tracer(scene, "", view(9, 66.5, 2, 90, 0, false));
            t.trace(-1, 0, 0);
            assertEquals(9 - 5.0625, t.distance, 1e-3);
            assertTrue(t.green > .3 && t.red < .05, "the art faces the room");
        }
    }

    private static double[] add(WorldEntityBaker.Prop p, double[] local) {
        return new double[] {p.x() + local[0], p.y() + local[1], p.z() + local[2]};
    }

    @Test
    void turnsItemDisplaysAndHangsFramedItemsOnTheWall() throws Exception {
        try (Assets assets = pack()) {
            var stack = new WorldEntities.Item("t:flat", false);
            var display =
                    new Display(
                            .5,
                            64.5,
                            .5,
                            0,
                            0,
                            "fixed",
                            ItemModels.identity(),
                            -1,
                            null,
                            stack,
                            "none");
            var frame =
                    new Frame(
                            7.03125, 66.5, 3.5, 5, stack, 0, true, false); // invisible, east-facing
            var scene = WorldEntityBaker.bake(assets, cube(), List.of(display, frame), NEAR);
            assertEquals(2, scene.props().size());

            double[][] item = extent(scene.baked().models().get(scene.props().get(0).model()));
            assertArrayEquals(
                    new double[] {0, 64, .5 - 1 / 32.0}, add(scene.props().get(0), item[0]), 1e-5);
            assertArrayEquals(
                    new double[] {1, 65, .5 + 1 / 32.0}, add(scene.props().get(0), item[1]), 1e-5);

            // Half size, flat against the wall face at x = 7, centred on the block face.
            double[][] framed = extent(scene.baked().models().get(scene.props().get(1).model()));
            double[] lo = add(scene.props().get(1), framed[0]),
                    hi = add(scene.props().get(1), framed[1]);
            assertArrayEquals(new double[] {7 - 1 / 64.0, 66.25, 3.25}, lo, 1e-5);
            assertArrayEquals(new double[] {7 + 1 / 64.0, 66.75, 3.75}, hi, 1e-5);

            WorldRendererTracer t = tracer(scene, "", view(10, 66.5, 3.5, 90, 0, false));
            t.trace(-1, 0, 0);
            assertEquals(3 - 1 / 64.0, t.distance, 1e-3);
            assertTrue(t.red > .3 && t.green < .05);
        }
    }
}
