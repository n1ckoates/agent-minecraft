package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.zip.*;
import net.minecraft.nbt.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class InputsTest {
    @TempDir Path dir;
    private static final SaveWorker.Area VIEW = new SaveWorker.Area(0, 0, 0, 16);

    @Test
    void tsvFiltersDistantBlocksAndProvidesMissingLight() throws IOException {
        Path file = dir.resolve("a.tsv"), out = dir.resolve("out");
        Files.writeString(
                file, "# comment\n0\t0\t0\tminecraft:oak_stairs\n90\t0\t0\tminecraft:stone\n");
        assertEquals(List.of("minecraft:oak_stairs"), Blocks.read(file, out, VIEW));
        assertEquals("0\t0\t0\tminecraft:oak_stairs\t0\n", Files.readString(out));
        Files.writeString(file, "0\t0\t0\tminecraft:dirt\t16\n");
        assertThrows(IOException.class, () -> Blocks.read(file, out, VIEW));
    }

    @Test
    void spongeSchematicsDecodeMultiByteIndicesAndCoordinates() throws IOException {
        for (boolean v3 : List.of(false, true)) {
            var schematic = new CompoundTag();
            schematic.putShort("Width", (short) 2);
            schematic.putShort("Length", (short) 2);
            schematic.putShort("Height", (short) 2);
            var blocks = v3 ? new CompoundTag() : schematic;
            var palette = new CompoundTag();
            palette.putInt("minecraft:air", 0);
            palette.putInt("minecraft:stone", 129);
            blocks.put("Palette", palette);
            blocks.putByteArray(
                    v3 ? "Data" : "BlockData", new byte[] {0, 0, 0, 0, 0, 0, (byte) 129, 1, 0});
            var root = schematic;
            if (v3) {
                // Version 3 reads Data from Blocks, never a stray top-level BlockData.
                schematic.putByteArray("BlockData", new byte[8]);
                schematic.put("Blocks", blocks);
                root = new CompoundTag();
                root.put("Schematic", schematic);
            }
            var file = dir.resolve("a.schem");
            NbtIo.writeCompressed(root, file);
            Blocks.read(file, dir.resolve("out"), VIEW);
            assertEquals("0\t1\t1\tminecraft:stone\t0\n", Files.readString(dir.resolve("out")));
            var coverage = Blocks.scan(file, 0, 0, 0, 1, 1, 1, (x, y, z, state, light) -> {});
            assertEquals(List.of(2, 2, 2), coverage.size());
        }
    }

    @Test
    void vanillaStructurePreservesPaletteAndLocalOrigin() throws Exception {
        var file = dir.resolve("a.nbt");
        Path client =
                Path.of(
                        net.minecraft.SharedConstants.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI());
        try (var jar = new ZipFile(client.toFile());
                var in =
                        jar.getInputStream(
                                jar.getEntry(
                                        "data/minecraft/structure/village/plains/houses/plains_small_house_1.nbt"))) {
            Files.copy(in, file);
        }
        var states = Blocks.read(file, dir.resolve("out"), VIEW);
        assertTrue(states.stream().anyMatch(s -> s.startsWith("minecraft:oak_stairs[")));
        assertTrue(Files.readAllLines(dir.resolve("out")).size() > 100);
    }

    @Test
    void regionDecodesNegativeChunksAndLightWithoutChangingTheSave() throws IOException {
        CompoundTag root = new CompoundTag(),
                section = new CompoundTag(),
                states = new CompoundTag();
        var palette = new ListTag();
        palette.add(StringTag.valueOf("minecraft:air"));
        palette.add(StringTag.valueOf("minecraft:stone"));
        states.put("palette", palette);
        long[] words = new long[256];
        words[0] = 1L << 60;
        states.putLongArray("data", words);
        section.put("block_states", states);
        section.putByte("Y", (byte) 0);
        byte[] light = new byte[2048];
        light[7] = (byte) 0x90;
        section.putByteArray("BlockLight", light);
        var sections = new ListTag();
        sections.add(section);
        root.put("sections", sections);
        var encoded = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(encoded))) {
            NbtIo.write(root, out);
        }
        Path file = dir.resolve("r.-1.0.mca");
        try (var region = new RandomAccessFile(file.toFile(), "rw")) {
            region.setLength(12288);
            region.seek(31 * 4);
            region.writeInt(2 << 8 | 1);
            region.seek(8192);
            region.writeInt(encoded.size() + 1);
            region.writeByte(2);
            region.write(encoded.toByteArray());
        }
        byte[] before = Files.readAllBytes(file);
        Blocks.read(dir, dir.resolve("out"), VIEW);
        assertEquals("-1\t0\t0\tminecraft:stone\t9\n", Files.readString(dir.resolve("out")));
        assertArrayEquals(before, Files.readAllBytes(file));
    }
}
