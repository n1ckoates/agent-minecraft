package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.nickoates.agentminecraft.preview.WorldEntities.Display;
import com.nickoates.agentminecraft.preview.WorldEntities.Entity;
import com.nickoates.agentminecraft.preview.WorldEntities.Frame;
import com.nickoates.agentminecraft.preview.WorldEntities.Painting;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.TagParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Saved entities from small made-up structures and regions; no game assets are needed. */
class WorldEntitiesTest {
    @TempDir Path dir;

    private static SaveWorker.Area view(double x, double y, double z) {
        return new SaveWorker.Area(x, y, z, 32);
    }

    private static double[] apply(List<Double> m, double x, double y, double z) {
        return new double[] {
            m.get(0) * x + m.get(1) * y + m.get(2) * z + m.get(3),
            m.get(4) * x + m.get(5) * y + m.get(6) * z + m.get(7),
            m.get(8) * x + m.get(9) * y + m.get(10) * z + m.get(11)
        };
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

        var read = WorldEntities.read(file, view(0, 2, 0));
        List<Entity> found = read.entities();
        assertEquals(Map.of("armor_stand", 1, "block_display", 1), read.skipped());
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
        double[] p = apply(block.transformation(), 1, 0, 0);
        assertArrayEquals(new double[] {1, 2, 1}, p, 1e-6);

        Display item = (Display) found.get(1);
        assertEquals(new WorldEntities.Item("demo:camera", true), item.item());
        assertEquals("fixed", item.context());
        assertEquals(-1, item.light());
        assertEquals(.5, item.transformation().get(3), 1e-6, "sixteen numbers are row-major");
        assertEquals(found, WorldEntities.read(file, view(0, 2, 0)).entities(), "value equality");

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

        // The Go renderer reads each record's components after a lower-case kind.
        JsonObject json = SaveWorker.entity(block);
        assertEquals("display", json.get("kind").getAsString());
        assertEquals(
                "minecraft:oak_stairs[facing=east,half=top]", json.get("blockState").getAsString());
        assertEquals(16, json.getAsJsonArray("transformation").size());
        // The same numbers the worker wrote when the matrix was a double array.
        assertEquals(
                new Gson()
                        .toJson(
                                WorldEntities.transformation(
                                        snbt(BLOCK_DISPLAY).get("transformation"))),
                json.get("transformation").toString());
        assertFalse(json.has("item"));
        JsonObject itemJson = SaveWorker.entity(item).getAsJsonObject("item");
        assertEquals("demo:camera", itemJson.get("model").getAsString());
        assertTrue(itemJson.get("flag").getAsBoolean());
        assertEquals("painting", SaveWorker.entity(painting).get("kind").getAsString());
        assertEquals("minecraft:sunset", SaveWorker.entity(painting).get("variant").getAsString());
        JsonObject frameJson = SaveWorker.entity(frame);
        assertEquals("frame", frameJson.get("kind").getAsString());
        assertTrue(frameJson.get("glow").getAsBoolean());
        assertEquals(3, frameJson.get("rotation").getAsInt());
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
        SaveWorker.Area camera = view(-12, 65, 4);

        for (Path source :
                List.of(
                        dir.resolve("world"),
                        dimension,
                        dimension.resolve("region"),
                        dimension.resolve("region/r.-1.0.mca"))) {
            List<Entity> found = WorldEntities.read(source, camera).entities();
            assertEquals(3, found.size(), source.toString());
            assertEquals(-10, found.getFirst().x(), "world coordinates come from Pos");
            assertTrue(
                    found.stream()
                            .anyMatch(e ->
                                    e instanceof Display d
                                            && "minecraft:stone".equals(d.blockState())),
                    "passengers are read too");
        }
        assertEquals(
                List.of(),
                WorldEntities.read(dimension.resolve("region/r.-1.0.mca"), view(5000, 65, 4))
                        .entities());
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
}
