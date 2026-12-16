package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;

import net.minecraft.nbt.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.DeflaterOutputStream;

import javax.imageio.ImageIO;

class InspectionTest {
    @TempDir Path dir;

    /** A chunk whose section 0 is air with stone at local (x, 0, z) and a chest above it. */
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

    private static JsonObject run(String... args) throws Exception {
        return Inspection.run(args);
    }

    @Test
    void inspectReportsExactStatesAndDefaultedProperties() throws Exception {
        Path world = world();
        var stone = run("inspect", world.toString(), "-13", "0", "5");
        assertEquals("block", stone.get("status").getAsString());
        assertEquals("minecraft:stone", stone.get("state").getAsString());
        assertEquals("minecraft:full", stone.getAsJsonObject("chunk").get("status").getAsString());
        assertEquals("minecraft:desert", stone.get("biome").getAsString());

        var stairs = run("inspect", world.toString(), "-13", "1", "5");
        assertEquals(
                "minecraft:oak_stairs[facing=east,half=bottom,shape=straight,waterlogged=false]",
                stairs.get("state").getAsString());
        assertEquals("minecraft:oak_stairs[facing=east]", stairs.get("stored").getAsString());
        assertEquals(3, stairs.getAsJsonArray("defaulted").size());
        assertEquals(7, stairs.getAsJsonObject("light").get("block").getAsInt());
        assertTrue(stairs.getAsJsonObject("light").get("sky").isJsonNull());
        assertEquals(
                "minecraft:sign", stairs.getAsJsonObject("blockEntity").get("id").getAsString());
    }

    @Test
    void inspectDistinguishesAirFromAbsentData() throws Exception {
        Path world = world();
        var air = run("inspect", world.toString(), "-12", "0", "5");
        assertEquals("air", air.get("status").getAsString());
        assertEquals("minecraft:air", air.get("state").getAsString());

        var unsaved = run("inspect", world.toString(), "-17", "0", "5");
        assertEquals("absent", unsaved.get("status").getAsString());
        assertTrue(unsaved.get("state").isJsonNull());
        assertTrue(unsaved.get("reason").getAsString().contains("chunk -2,0 is not saved"));

        var noRegion = run("inspect", world.toString(), "3", "0", "5");
        assertTrue(noRegion.get("reason").getAsString().contains("r.0.0.mca"));

        var tooHigh = run("inspect", world.toString(), "-13", "40", "5");
        assertEquals("absent", tooHigh.get("status").getAsString());
        assertTrue(tooHigh.get("reason").getAsString().contains("0 to 15"));

        // A single region file input is read in place, without writing to it.
        Path file = world.resolve("dimensions/minecraft/overworld/region/r.-1.0.mca");
        byte[] before = Files.readAllBytes(file);
        assertEquals(
                "block",
                run("inspect", file.toString(), "-13", "0", "5").get("status").getAsString());
        assertArrayEquals(before, Files.readAllBytes(file));
    }

    @Test
    void inspectExportsUseLocalBounds() throws Exception {
        Path tsv = dir.resolve("a.tsv");
        Files.writeString(tsv, "1\t2\t3\tminecraft:lantern\t15\n");
        assertEquals(
                "minecraft:lantern[hanging=false,waterlogged=false]",
                run("inspect", tsv.toString(), "1", "2", "3").get("state").getAsString());
        var unlisted = run("inspect", tsv.toString(), "0", "0", "0");
        assertEquals("air", unlisted.get("status").getAsString());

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
        for (int n : new int[] {0, 0, 0}) pos.add(IntTag.valueOf(n));
        block.put("pos", pos);
        var blocks = new ListTag();
        blocks.add(block);
        structure.put("blocks", blocks);
        Path nbt = dir.resolve("a.nbt");
        NbtIo.writeCompressed(structure, nbt);
        assertEquals(
                "block", run("inspect", nbt.toString(), "0", "0", "0").get("status").getAsString());
        var hole = run("inspect", nbt.toString(), "1", "0", "0");
        assertEquals("minecraft:structure_void", hole.get("state").getAsString());
        assertEquals(
                "absent",
                run("inspect", nbt.toString(), "2", "0", "0").get("status").getAsString());
    }

    @Test
    void sliceDrawsCutBlocksFloorsVoidAndAbsentChunks() throws Exception {
        Path world = world(), out = dir.resolve("plan.png");
        var result =
                run(
                        "slice",
                        world.toString(),
                        "--y",
                        "1",
                        "--from",
                        "-20,0",
                        "--to",
                        "-11,9",
                        "--scale",
                        "8",
                        "--out",
                        out.toString());
        assertEquals(out.toString(), result.get("output").getAsString());
        assertEquals("-20,0", result.getAsJsonObject("bounds").get("from").getAsString());
        var columns = result.getAsJsonObject("columns");
        assertEquals(1, columns.get("cut").getAsInt()); // the stairs
        assertEquals(40, columns.get("absent").getAsInt()); // x -20..-17 is chunk -2
        assertEquals(59, columns.get("empty").getAsInt());
        assertEquals(1, result.get("absentChunks").getAsInt());

        var image = ImageIO.read(out.toFile());
        assertEquals(result.get("width").getAsInt(), image.getWidth());
        int left = 52, top = 46, scale = 8;
        int absent = image.getRGB(left + 4, top + 4) & 0xFFFFFF;
        int empty = image.getRGB(left + 8 * scale + 4, top + 1 * scale + 4) & 0xFFFFFF;
        int stairs = image.getRGB(left + 7 * scale + 4, top + 5 * scale + 4) & 0xFFFFFF;
        assertEquals(0x15171c, empty);
        assertTrue(absent == 0x3b3442 || absent == 0x24202a);
        assertNotEquals(empty, stairs);
        assertNotEquals(absent, stairs);
    }

    @Test
    void sliceFindsBoundsAutomaticallyAndShowsLowerFloors() throws Exception {
        Path tsv = dir.resolve("room.tsv"), out = dir.resolve("room.png");
        var rows = new StringBuilder();
        for (int x = 0; x < 5; x++)
            for (int z = 0; z < 5; z++) {
                rows.append(x)
                        .append('\t')
                        .append(0)
                        .append('\t')
                        .append(z)
                        .append("\tminecraft:oak_planks\n");
                if (x == 0 || z == 0 || x == 4 || z == 4)
                    rows.append(x)
                            .append('\t')
                            .append(1)
                            .append('\t')
                            .append(z)
                            .append("\tminecraft:stone_bricks\n");
            }
        Files.writeString(tsv, rows);
        var result = run("slice", tsv.toString(), "--y", "1", "--out", out.toString());
        assertEquals("-1,-1", result.getAsJsonObject("bounds").get("from").getAsString());
        assertEquals("5,5", result.getAsJsonObject("bounds").get("to").getAsString());
        var columns = result.getAsJsonObject("columns");
        assertEquals(16, columns.get("cut").getAsInt());
        assertEquals(9, columns.get("below").getAsInt());
        assertEquals("export-local", result.get("coordinates").getAsString());
        assertEquals(16, result.getAsJsonObject("layer").get("minecraft:stone_bricks").getAsInt());
        assertThrows(
                IOException.class,
                () -> run("slice", tsv.toString(), "--y", "9", "--out", out.toString()));
    }

    @Test
    void argumentsAreChecked() {
        assertThrows(
                IllegalArgumentException.class, () -> run("inspect", dir.toString(), "1", "2"));
        assertThrows(
                IllegalArgumentException.class,
                () -> run("inspect", dir.toString(), "1", "2", "x"));
        assertThrows(
                IllegalArgumentException.class, () -> run("slice", dir.toString(), "--y", "1"));
        assertThrows(
                IllegalArgumentException.class,
                () -> run("slice", dir.toString(), "--y", "1", "--out", "a.png", "--from", "1,2"));
        assertThrows(
                IllegalArgumentException.class,
                () -> run("slice", dir.toString(), "--y", "1", "--out", "a.png", "--depth", "99"));
        assertThrows(
                IllegalArgumentException.class,
                () -> run("slice", dir.toString(), "--y", "1", "--out", "a.png", "--bogus", "1"));
        assertThrows(IllegalArgumentException.class, () -> run("bogus"));
    }
}
