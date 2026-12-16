package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import net.minecraft.nbt.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.zip.*;

import javax.imageio.ImageIO;

class InputsTest {
    @TempDir Path dir;
    private static final WorldView VIEW =
            new WorldView(0, 0, 0, 0, 0, 100, 100, 70, 1, false, 0.5, false, 16);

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
                schematic.put("Blocks", blocks);
                root = new CompoundTag();
                root.put("Schematic", schematic);
            }
            var file = dir.resolve("a.schem");
            NbtIo.writeCompressed(root, file);
            Blocks.read(file, dir.resolve("out"), VIEW);
            assertEquals("0\t1\t1\tminecraft:stone\t0\n", Files.readString(dir.resolve("out")));
        }
    }

    @Test
    void vanillaStructurePreservesPaletteAndLocalOrigin() throws IOException {
        var file = dir.resolve("a.nbt");
        try (var jar = new ZipFile(Main.CLIENT.toFile());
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

    @Test
    void defaultBlockPropertiesAndPartialOverridesUseTheRegistry() throws Exception {
        try (var assets = new Assets(Main.CLIENT, null)) {
            var names =
                    List.of(
                            "minecraft:oak_stairs",
                            "minecraft:oak_stairs[facing=north,half=bottom,shape=straight,waterlogged=false]",
                            "minecraft:oak_stairs[facing=south]");
            var baked = Baker.bake(assets, names);
            // Every baked variant has its own index. Compare actual quads.
            var geometry =
                    names.stream()
                            .map(id -> baked.states().get(id).parts().getFirst().getFirst().model())
                            .map(baked.models()::get)
                            .toList();
            assertEquals(geometry.getFirst(), geometry.get(1));
            assertNotEquals(geometry.getFirst(), geometry.get(2));
        }
    }

    @Test
    void textureKeepsPixelsAndAlphaFromZipOverlay() throws Exception {
        var pack = dir.resolve("pack.zip");
        try (var zip = new ZipOutputStream(Files.newOutputStream(pack))) {
            var img = new BufferedImage(2, 4, BufferedImage.TYPE_INT_ARGB);
            img.setRGB(1, 2, 0x804080FF);
            zip.putNextEntry(new ZipEntry("assets/minecraft/textures/block/stone.png"));
            ImageIO.write(img, "png", zip);
        }
        try (var assets = new Assets(Main.CLIENT, pack)) {
            var img = Pictures.texture(assets, "block/stone", 4, 1);
            assertEquals(8, img.getWidth());
            assertEquals(0x804080FF, img.getRGB(4, 3));
            assertEquals(0, img.getRGB(3, 3));
            assertThrows(IOException.class, () -> Pictures.texture(assets, "block/stone", 1, 2));
        }
    }

    @Test
    void timelineMustAdvance() {
        assertEquals(List.of(0, 1, 45), Main.ticks("0,1,45"));
        for (String invalid : List.of("10,9", "-1", "2,2", "1201", "3,"))
            assertThrows(IllegalArgumentException.class, () -> Main.ticks(invalid));
    }
}
