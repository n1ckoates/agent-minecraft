package com.nickoates.agentminecraft.preview;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import net.minecraft.nbt.*;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

/**
 * Reads blocks from structures, schematics, saved worlds and region files, strictly read-only. The
 * Go preview asks for them through {@link SaveWorker}.
 */
final class Blocks {
    /** Receives each non-air block inside the requested bounds. */
    interface Sink {
        void block(int x, int y, int z, String state, int light) throws IOException;
    }

    /**
     * What a scan could see. For saved worlds, {@code chunks} maps each stored chunk in range
     * ({@link #chunkKey}) to its generation status; other cells are absent. For exports, {@code
     * size} is the stored X, Y, Z extent from the origin, or null for a TSV listing, where every
     * unlisted cell counts as air.
     */
    record Coverage(boolean world, Map<Long, String> chunks, List<Integer> size) {}

    private final Sink sink;
    private final Set<String> states = new LinkedHashSet<>();
    private final Map<Long, String> chunks = new HashMap<>();
    private final double lowX, highX, lowY, highY, lowZ, highZ, sectionLow, sectionHigh;
    private final int chunkX0, chunkX1, chunkZ0, chunkZ1;
    private List<Integer> size;
    private int count;

    private Blocks(Sink sink, double[] filter, double[] sections, int[] chunkRange) {
        this.sink = sink;
        lowX = filter[0];
        lowY = filter[1];
        lowZ = filter[2];
        highX = filter[3];
        highY = filter[4];
        highZ = filter[5];
        sectionLow = sections[0];
        sectionHigh = sections[1];
        chunkX0 = chunkRange[0];
        chunkX1 = chunkRange[1];
        chunkZ0 = chunkRange[2];
        chunkZ1 = chunkRange[3];
    }

    /**
     * Writes the non-air blocks within {@code view.distance() + 1} of the eye on every axis to
     * {@code target} as x, y, z, state and light rows, and returns their distinct states.
     */
    static List<String> read(Path source, Path target, SaveWorker.Area view) throws IOException {
        try (var out = Files.newBufferedWriter(target)) {
            double d = view.distance();
            Blocks b =
                    new Blocks(
                            (x, y, z, state, light) ->
                                    out.write(
                                            x + "\t" + y + "\t" + z + "\t" + state + "\t" + light
                                                    + "\n"),
                            new double[] {
                                view.x() - d - 1,
                                view.y() - d - 1,
                                view.z() - d - 1,
                                view.x() + d + 1,
                                view.y() + d + 1,
                                view.z() + d + 1
                            },
                            new double[] {view.y() - d, view.y() + d},
                            new int[] {
                                chunk(view.x() - d),
                                chunk(view.x() + d),
                                chunk(view.z() - d),
                                chunk(view.z() + d)
                            });
            b.load(source);
            // A save can contain only displays. Decide emptiness once the renderer has both inputs.
            return List.copyOf(b.states);
        }
    }

    /**
     * Streams the non-air blocks of any supported source inside an inclusive box, in the source's
     * own coordinates, and reports which cells the source actually stores.
     */
    static Coverage scan(Path source, int x0, int y0, int z0, int x1, int y1, int z1, Sink sink)
            throws IOException {
        Blocks b =
                new Blocks(
                        sink,
                        new double[] {x0, y0, z0, x1, y1, z1},
                        new double[] {y0, y1},
                        new int[] {x0 >> 4, x1 >> 4, z0 >> 4, z1 >> 4});
        boolean world = b.load(source);
        return new Coverage(world, Map.copyOf(b.chunks), b.size);
    }

    static long chunkKey(int chunkX, int chunkZ) {
        return (long) chunkX << 32 | (chunkZ & 0xFFFFFFFFL);
    }

    /** Returns true for saved world input. */
    private boolean load(Path source) throws IOException {
        if (Files.isDirectory(source) || source.toString().endsWith(".mca")) {
            region(source);
            return true;
        }
        if (source.toString().endsWith(".nbt") || source.toString().endsWith(".schem")) {
            CompoundTag root = nbt(source);
            if (source.toString().endsWith(".schem"))
                schematic(root.getCompound("Schematic").orElse(root));
            else structure(root);
        } else tsv(source);
        return false;
    }

    private static CompoundTag nbt(Path source) throws IOException {
        try (var in = new BufferedInputStream(Files.newInputStream(source))) {
            in.mark(2);
            boolean gzip = in.read() == 31 && in.read() == 139;
            in.reset();
            var limit = NbtAccounter.create(256L << 20);
            return gzip
                    ? NbtIo.readCompressed(in, limit)
                    : NbtIo.read(new DataInputStream(in), limit);
        }
    }

    private void block(int x, int y, int z, String state, int light) throws IOException {
        if (x < lowX || x > highX || y < lowY || y > highY || z < lowZ || z > highZ) return;
        if (air(state)) return;
        if (++count > 5_000_000)
            throw new IOException(
                    "Scene exceeds five million blocks. Reduce --distance, the area or --depth.");
        if (states.add(state)) {
            if (state.isBlank()
                    || state.chars().anyMatch(Character::isWhitespace)
                    || state.length() > 2048)
                throw new IOException("Invalid block state: " + state);
            if (states.size() > 65536) throw new IOException("Too many different block states");
        }
        sink.block(x, y, z, state, light);
    }

    static boolean air(String state) {
        return state.equals("minecraft:air")
                || state.equals("minecraft:cave_air")
                || state.equals("minecraft:void_air")
                || state.equals("minecraft:structure_void");
    }

    private void tsv(Path file) throws IOException {
        try (var reader = Files.newBufferedReader(file)) {
            int number = 0;
            for (String line; (line = reader.readLine()) != null; ) {
                number++;
                if (line.isBlank() || line.startsWith("#")) continue;
                var row = line.split("\t", -1);
                try {
                    if (row.length != 4 && row.length != 5) throw new IllegalArgumentException();
                    int light = row.length == 4 ? 0 : Integer.parseInt(row[4]);
                    if (light < 0 || light > 15 || row[3].isBlank())
                        throw new IllegalArgumentException();
                    block(
                            Integer.parseInt(row[0]),
                            Integer.parseInt(row[1]),
                            Integer.parseInt(row[2]),
                            row[3],
                            light);
                } catch (IllegalArgumentException e) {
                    throw new IOException(
                            file
                                    + ":"
                                    + number
                                    + " expected tab-separated x, y, z, state and optional light"
                                    + " 0..15");
                }
            }
        }
    }

    static String[] palette(ListTag list) throws IOException {
        String[] states = new String[list.size()];
        for (int i = 0; i < states.length; i++) {
            if (list.getString(i).isPresent()) {
                states[i] = list.getString(i).get();
                continue;
            }
            var data = list.getCompoundOrEmpty(i);
            String id =
                    data.getString("id")
                            .or(() -> data.getString("Name"))
                            .orElseThrow(() -> new IOException("Block palette entry missing id"));
            CompoundTag props =
                    data.getCompound("properties")
                            .orElseGet(() -> data.getCompoundOrEmpty("Properties"));
            var entries = new StringJoiner(",", "[", "]");
            for (var key : new TreeSet<>(props.keySet()))
                entries.add(key + "=" + props.getStringOr(key, ""));
            states[i] = props.isEmpty() ? id : id + entries;
        }
        return states;
    }

    private void structure(CompoundTag root) throws IOException {
        var list =
                root.getList("palette")
                        .orElseGet(() -> root.getListOrEmpty("palettes").getListOrEmpty(0));
        var names = palette(list);
        var extent = root.getListOrEmpty("size");
        if (extent.size() == 3)
            size = List.of(extent.getIntOr(0, 0), extent.getIntOr(1, 0), extent.getIntOr(2, 0));
        for (Tag entry : root.getListOrEmpty("blocks")) {
            if (!(entry instanceof CompoundTag b)) throw new IOException("Invalid structure block");
            int index = b.getIntOr("state", -1);
            var pos = b.getListOrEmpty("pos");
            if (index < 0 || index >= names.length || pos.size() != 3)
                throw new IOException("Bad structure palette index or position");
            block(pos.getIntOr(0, 0), pos.getIntOr(1, 0), pos.getIntOr(2, 0), names[index], 0);
        }
    }

    private void schematic(CompoundTag root) throws IOException {
        int w = root.getIntOr("Width", 0) & 65535,
                h = root.getIntOr("Height", 0) & 65535,
                d = root.getIntOr("Length", 0) & 65535;
        // Sponge v3 nests palette and data in Blocks; v2 keeps them on the root as BlockData.
        var nested = root.getCompound("Blocks");
        var blocks = nested.orElse(root);
        var palette = blocks.getCompoundOrEmpty("Palette");
        Map<Integer, String> names = new HashMap<>();
        for (var state : palette.keySet()) names.put(palette.getIntOr(state, -1), state);
        var bytes =
                blocks.getByteArray(nested.isPresent() ? "Data" : "BlockData")
                        .orElseThrow(() -> new IOException("Expected Sponge v2/v3 block data"));
        size = List.of(w, h, d);
        long volume = (long) w * h * d;
        if (volume < 1 || volume > bytes.length)
            throw new IOException("Invalid schematic dimensions");
        var stream = new ByteArrayInputStream(bytes);
        for (int i = 0; i < volume; i++) {
            int id = 0;
            for (int shift = 0; ; shift += 7) {
                int b = stream.read();
                if (b < 0 || shift > 28) throw new IOException("Malformed schematic palette index");
                id |= (b & 127) << shift;
                if (b < 128) break;
            }
            if (!names.containsKey(id)) throw new IOException("Unknown palette index " + id);
            block(i % w, i / (w * d), i / w % d, names.get(id), 0);
        }
    }

    /** The folder of r.X.Z.mca files a world, dimension or region input refers to. */
    static Path regionDirectory(Path input) {
        if (Files.isRegularFile(input)) return input.getParent();
        if (Files.isDirectory(input.resolve("dimensions/minecraft/overworld/region")))
            return input.resolve("dimensions/minecraft/overworld/region");
        if (Files.isDirectory(input.resolve("region"))) return input.resolve("region");
        return input;
    }

    /** One saved chunk, or null when the input does not store it. Never writes to the save. */
    static CompoundTag chunk(Path input, int chunkX, int chunkZ) throws IOException {
        String name = "r." + (chunkX >> 5) + "." + (chunkZ >> 5) + ".mca";
        if (Files.isRegularFile(input) && !input.getFileName().toString().equals(name)) return null;
        Path file = Files.isRegularFile(input) ? input : regionDirectory(input).resolve(name);
        if (!Files.isRegularFile(file)) return null;
        try (var region = new RandomAccessFile(file.toFile(), "r")) {
            return chunk(region, file, chunkX, chunkZ);
        }
    }

    // Open region files strictly read-only. Minecraft's RegionFile constructor can write headers.
    static CompoundTag chunk(RandomAccessFile region, Path file, int x, int z) throws IOException {
        if (region.length() < 8192) return null;
        region.seek(4L * ((x & 31) + 32 * (z & 31)));
        int loc = region.readInt();
        if (loc == 0) return null;
        long start = (loc >>> 8) * 4096L;
        if (start + 5 > region.length()) throw new IOException("Invalid chunk offset in " + file);
        region.seek(start);
        int len = region.readInt() - 1, kind = region.readUnsignedByte();
        if (len < 0 || len > (loc & 255) * 4096 - 5 || start + 5 + len > region.length())
            throw new IOException("Invalid chunk size in " + file);
        RegionFileVersion version = RegionFileVersion.fromId(kind & 127);
        // fromId returns one shared instance per id, so comparing ids matches the instance check.
        if (version == null || version.getId() == RegionFileVersion.VERSION_CUSTOM.getId())
            throw new IOException("Unknown chunk compression " + kind);
        InputStream raw;
        if ((kind & 128) != 0)
            raw = Files.newInputStream(file.resolveSibling("c." + x + "." + z + ".mcc"));
        else {
            byte[] bytes = new byte[len];
            region.readFully(bytes);
            raw = new ByteArrayInputStream(bytes);
        }
        try (raw;
                var stream = new DataInputStream(new BufferedInputStream(version.wrap(raw)))) {
            return NbtIo.read(stream, NbtAccounter.create(64L << 20));
        }
    }

    private void region(Path input) throws IOException {
        boolean single = Files.isRegularFile(input);
        Path dir = regionDirectory(input);
        int x0 = chunkX0, x1 = chunkX1, z0 = chunkZ0, z1 = chunkZ1;
        for (int rx = x0 >> 5; rx <= x1 >> 5; rx++)
            for (int rz = z0 >> 5; rz <= z1 >> 5; rz++) {
                String name = "r." + rx + "." + rz + ".mca";
                if (single && !input.getFileName().toString().equals(name)) continue;
                Path file = single ? input : dir.resolve(name);
                if (!Files.isRegularFile(file)) continue;
                try (var region = new RandomAccessFile(file.toFile(), "r")) {
                    for (int z = Math.max(z0, rz * 32); z <= Math.min(z1, rz * 32 + 31); z++)
                        for (int x = Math.max(x0, rx * 32); x <= Math.min(x1, rx * 32 + 31); x++) {
                            CompoundTag data = chunk(region, file, x, z);
                            if (data == null) continue;
                            chunks.put(
                                    chunkKey(x, z),
                                    data.getString("status")
                                            .or(() -> data.getString("Status"))
                                            .orElse(""));
                            for (Tag tag : data.getListOrEmpty("sections"))
                                if (tag instanceof CompoundTag section) section(section, x, z);
                        }
                }
            }
    }

    private static int chunk(double coordinate) {
        return (int) Math.floor(coordinate / 16);
    }

    /**
     * Palette indices of a section's 4096 cells in Y, Z, X order, or null when the section is
     * uniform.
     */
    static int[] indices(CompoundTag states, int paletteSize, String where) throws IOException {
        if (paletteSize <= 1) return null;
        long[] data = states.getLongArray("data").orElse(null);
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(paletteSize - 1)), per = 64 / bits;
        if (data == null || data.length < Math.ceilDiv(4096, per))
            throw new IOException("Incomplete section palette at " + where);
        int[] out = new int[4096];
        for (int i = 0; i < 4096; i++) {
            int pos = (int) (data[i / per] >>> (i % per * bits)) & ((1 << bits) - 1);
            if (pos >= paletteSize) throw new IOException("Invalid section palette index " + pos);
            out[i] = pos;
        }
        return out;
    }

    static String[] sectionPalette(CompoundTag section) throws IOException {
        return palette(section.getCompoundOrEmpty("block_states").getListOrEmpty("palette"));
    }

    private void section(CompoundTag s, int x, int z) throws IOException {
        int y = s.getIntOr("Y", 0) * 16;
        if (y + 15 < sectionLow || y > sectionHigh) return;
        var states = s.getCompoundOrEmpty("block_states");
        var names = palette(states.getListOrEmpty("palette"));
        if (names.length == 0 || (names.length == 1 && air(names[0]))) return;
        int[] index = indices(states, names.length, x + "," + y + "," + z);
        byte[] lights = s.getByteArray("BlockLight").orElse(null);
        for (int i = 0; i < 4096; i++) {
            int pos = index == null ? 0 : index[i];
            int light =
                    lights != null && lights.length == 2048
                            ? (lights[i >> 1] >>> ((i & 1) * 4)) & 15
                            : 0;
            block(x * 16 + (i & 15), y + (i >> 8), z * 16 + ((i >> 4) & 15), names[pos], light);
        }
    }
}
