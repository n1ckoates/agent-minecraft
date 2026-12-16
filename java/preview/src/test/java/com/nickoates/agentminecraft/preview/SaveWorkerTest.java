package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.DeflaterOutputStream;
import net.minecraft.nbt.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The requests the Go preview sends for saved worlds and structures. */
class SaveWorkerTest {
    @TempDir Path dir;

    /** A chunk whose section 0 is air with stone at local (x, 0, z) and stairs and a sign above. */
    private static CompoundTag chunk(int localX, int localZ, int worldX, int worldZ) {
        CompoundTag root = new CompoundTag(),
                section = new CompoundTag(),
                states = new CompoundTag();
        var palette = new ListTag();
        palette.add(StringTag.valueOf("minecraft:air"));
        var stone = new CompoundTag();
        stone.putString("Name", "minecraft:stone");
        palette.add(stone);
        var stairs = new CompoundTag();
        stairs.putString("Name", "minecraft:oak_stairs");
        var props = new CompoundTag();
        props.putString("facing", "east");
        stairs.put("Properties", props);
        palette.add(stairs);
        states.put("palette", palette);
        long[] words = new long[256];
        int i = localZ << 4 | localX, above = 1 << 8 | i;
        words[i / 16] |= 1L << (i % 16 * 4);
        words[above / 16] |= 2L << (above % 16 * 4);
        states.putLongArray("data", words);
        section.put("block_states", states);
        section.putByte("Y", (byte) 0);
        var biomes = new CompoundTag();
        var biomePalette = new ListTag();
        biomePalette.add(StringTag.valueOf("minecraft:desert"));
        biomes.put("palette", biomePalette);
        section.put("biomes", biomes);
        byte[] light = new byte[2048];
        light[above >> 1] = (byte) ((above & 1) == 0 ? 0x07 : 0x70);
        section.putByteArray("BlockLight", light);
        var lightOnly = new CompoundTag();
        lightOnly.putByte("Y", (byte) -1);
        var sections = new ListTag();
        sections.add(lightOnly);
        sections.add(section);
        root.put("sections", sections);
        root.putString("status", "minecraft:full");
        var entity = new CompoundTag();
        entity.putString("id", "minecraft:sign");
        entity.putInt("x", worldX);
        entity.putInt("y", 1);
        entity.putInt("z", worldZ);
        var entities = new ListTag();
        entities.add(entity);
        root.put("block_entities", entities);
        return root;
    }

    /** Writes chunks into one region file, keyed by their index within it. */
    private static void region(Path file, Map<Integer, CompoundTag> chunks) throws IOException {
        try (var region = new RandomAccessFile(file.toFile(), "rw")) {
            region.setLength(8192);
            int sector = 2;
            for (var entry : chunks.entrySet()) {
                var encoded = new ByteArrayOutputStream();
                try (var out = new DataOutputStream(new DeflaterOutputStream(encoded))) {
                    NbtIo.write(entry.getValue(), out);
                }
                int sectors = Math.ceilDiv(encoded.size() + 5, 4096);
                region.seek(entry.getKey() * 4L);
                region.writeInt(sector << 8 | sectors);
                region.seek(sector * 4096L);
                region.writeInt(encoded.size() + 1);
                region.writeByte(2);
                region.write(encoded.toByteArray());
                sector += sectors;
                region.setLength(sector * 4096L);
            }
        }
    }

    /** Region r.-1.0 holds chunk (-1, 0) only; chunk (-2, 0) is absent. */
    private Path world() throws IOException {
        Path regions = dir.resolve("world/dimensions/minecraft/overworld/region");
        Files.createDirectories(regions);
        region(regions.resolve("r.-1.0.mca"), Map.of(31, chunk(3, 5, -13, 5)));
        return dir.resolve("world");
    }

    private static JsonObject run(String json) throws Exception {
        // Round-trip through text, as the worker would print it.
        return JsonParser.parseString(
                        SaveWorker.run(JsonParser.parseString(json).getAsJsonObject()).toString())
                .getAsJsonObject();
    }

    private static String quote(Path path) {
        return new com.google.gson.JsonPrimitive(path.toString()).toString();
    }

    private JsonObject cell(Path input, int x, int y, int z) throws Exception {
        return run(
                "{\"op\":\"cell\",\"input\":%s,\"x\":%d,\"y\":%d,\"z\":%d}"
                        .formatted(quote(input), x, y, z));
    }

    @Test
    void cellReportsStoredStateLightBiomeAndBlockEntity() throws Exception {
        Path world = world();
        var stone = cell(world, -13, 0, 5).getAsJsonObject("chunk");
        assertEquals("minecraft:full", stone.get("status").getAsString());
        assertEquals("minecraft:stone", stone.get("stored").getAsString());
        assertEquals("minecraft:desert", stone.get("biome").getAsString());
        assertEquals(0, stone.getAsJsonArray("blockEntities").size());
        assertEquals(List.of(0), List.of(stone.getAsJsonArray("sections").get(0).getAsInt()));

        var stairs = cell(world, -13, 1, 5).getAsJsonObject("chunk");
        assertEquals("minecraft:oak_stairs[facing=east]", stairs.get("stored").getAsString());
        assertEquals(7, stairs.get("blockLight").getAsInt());
        assertTrue(stairs.get("skyLight").isJsonNull());
        var sign = stairs.getAsJsonArray("blockEntities").get(0).getAsJsonObject();
        assertEquals("minecraft:sign", sign.get("id").getAsString());
        assertTrue(sign.get("snbt").getAsString().contains("x:-13"));

        assertEquals(
                "minecraft:air",
                cell(world, -12, 0, 5).getAsJsonObject("chunk").get("stored").getAsString());
    }

    @Test
    void cellLeavesOutWhatTheSaveDoesNotStore() throws Exception {
        Path world = world();
        assertTrue(cell(world, -17, 0, 5).get("chunk").isJsonNull(), "chunk -2,0 is not saved");
        assertTrue(cell(world, 3, 0, 5).get("chunk").isJsonNull(), "no region r.0.0");
        var high = cell(world, -13, 40, 5).getAsJsonObject("chunk");
        assertEquals(1, high.getAsJsonArray("sections").size());
        assertFalse(high.has("stored"));

        // A single region file input is read in place, without writing to it.
        Path file = world.resolve("dimensions/minecraft/overworld/region/r.-1.0.mca");
        byte[] before = Files.readAllBytes(file);
        assertEquals(
                "minecraft:stone",
                cell(file, -13, 0, 5).getAsJsonObject("chunk").get("stored").getAsString());
        assertArrayEquals(before, Files.readAllBytes(file));
        assertThrows(IOException.class, () -> cell(dir.resolve("missing"), 0, 0, 0));
    }

    @Test
    void chunkKeysKeepBothSignedCoordinates() {
        for (int[] c : new int[][] {{-1, -2}, {3, -4}, {-5, 6}, {Integer.MIN_VALUE, -1}}) {
            long key = Blocks.chunkKey(c[0], c[1]);
            assertEquals(c[0], (int) (key >> 32));
            assertEquals(c[1], (int) key);
        }
    }

    @Test
    void customChunkCompressionIsRejected() throws Exception {
        Path file = dir.resolve("r.0.0.mca");
        try (var region = new RandomAccessFile(file.toFile(), "rw")) {
            region.setLength(12288);
            region.writeInt(2 << 8 | 1);
            region.seek(8192);
            region.writeInt(1);
            region.writeByte(127);
        }
        var error = assertThrows(IOException.class, () -> Blocks.chunk(file, 0, 0));
        assertEquals("Unknown chunk compression 127", error.getMessage());
    }

    @Test
    void scanReportsStoredChunksExtentAndExportSize() throws Exception {
        Path world = world(), tsv = dir.resolve("scan.tsv");
        var result =
                run(
                        "{\"op\":\"scan\",\"input\":%s,\"box\":[-20,0,0,-11,1,9],\"tsv\":%s}"
                                .formatted(quote(world), quote(tsv)));
        assertTrue(result.get("world").getAsBoolean());
        assertEquals("minecraft:full", result.getAsJsonObject("chunks").get("-1,0").getAsString());
        assertFalse(result.getAsJsonObject("chunks").has("-2,0"));
        assertFalse(result.has("size"));
        assertEquals("[-13,5,-13,5]", result.get("extent").toString());
        assertEquals(
                List.of(
                        "-13\t0\t5\tminecraft:stone\t0",
                        "-13\t1\t5\tminecraft:oak_stairs[facing=east]\t7"),
                Files.readAllLines(tsv));

        var structure = new CompoundTag();
        var size = new ListTag();
        for (int n : new int[] {2, 1, 1}) size.add(IntTag.valueOf(n));
        structure.put("size", size);
        var palette = new ListTag();
        var stone = new CompoundTag();
        stone.putString("Name", "minecraft:stone");
        palette.add(stone);
        structure.put("palette", palette);
        var block = new CompoundTag();
        block.putInt("state", 0);
        var pos = new ListTag();
        for (int n : new int[] {1, 0, 0}) pos.add(IntTag.valueOf(n));
        block.put("pos", pos);
        var blocks = new ListTag();
        blocks.add(block);
        structure.put("blocks", blocks);
        Path nbt = dir.resolve("a.nbt");
        NbtIo.writeCompressed(structure, nbt);
        var export =
                run("{\"op\":\"scan\",\"input\":%s,\"box\":[0,0,0,0,0,0]}".formatted(quote(nbt)));
        assertFalse(export.get("world").getAsBoolean());
        assertEquals("[2,1,1]", export.get("size").toString());
        assertFalse(export.has("extent"), "the only block is outside the box");
    }

    @Test
    void readWritesBlocksAndReturnsEntitiesForTheRenderer() throws Exception {
        Path file = dir.resolve("room.nbt"), tsv = dir.resolve("room.tsv");
        NbtIo.writeCompressed(
                TagParser.parseCompoundFully(
                        """
                        {size:[1,1,1],palette:[{Name:"minecraft:stone"}],
                         blocks:[{state:0,pos:[0,0,0]}],
                         entities:[{pos:[0.5d,1d,0.5d],nbt:{id:"minecraft:glow_item_frame",Facing:1b,
                                    Item:{id:"minecraft:filled_map",count:1}}},
                                   {pos:[0.5d,1d,0.5d],nbt:{id:"minecraft:pig"}}]}\
                        """),
                file);
        var result =
                run(
                        "{\"op\":\"read\",\"input\":%s,\"tsv\":%s,\"view\":{\"x\":0.5,\"y\":2,\"z\":-3,\"distance\":16}}"
                                .formatted(quote(file), quote(tsv)));
        assertEquals("[\"minecraft:stone\"]", result.get("states").toString());
        assertEquals("0\t0\t0\tminecraft:stone\t0\n", Files.readString(tsv));
        assertEquals(
                "[\"minecraft:glow_item_frame[map=true]\"]", result.get("entityStates").toString());
        assertEquals(1, result.getAsJsonObject("skipped").get("pig").getAsInt());
        var frame = result.getAsJsonArray("entities").get(0).getAsJsonObject();
        assertEquals("frame", frame.get("kind").getAsString());
        assertEquals(
                "minecraft:filled_map", frame.getAsJsonObject("item").get("model").getAsString());
        assertEquals(1, frame.get("facing").getAsInt());
    }

    @Test
    void requestsAreChecked() {
        assertThrows(
                IllegalArgumentException.class,
                () -> run("{\"op\":\"bogus\",\"input\":%s}".formatted(quote(dir))));
        assertThrows(
                IllegalArgumentException.class,
                () -> run("{\"op\":\"scan\",\"input\":%s,\"box\":[1]}".formatted(quote(dir))));
        assertThrows(IllegalArgumentException.class, () -> run("{\"op\":\"read\"}"));
    }
}
