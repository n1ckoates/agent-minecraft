package dev.mcpreview;

import net.minecraft.nbt.*;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Convert offline block sources into one read-only scene for the CPU renderer. */
final class Blocks {
    private final BufferedWriter writer;
    private final WorldView camera;
    private final Set<String> states = new LinkedHashSet<>();
    private int count;

    private Blocks(BufferedWriter writer, WorldView camera) {
        this.writer = writer;
        this.camera = camera;
    }

    static List<String> read(Path source, Path target, WorldView view) throws IOException {
        try (var out = Files.newBufferedWriter(target)) {
            Blocks b = new Blocks(out, view);
            if (Files.isDirectory(source) || source.toString().endsWith(".mca")) b.region(source);
            else if (source.toString().endsWith(".nbt") || source.toString().endsWith(".schem")) {
                CompoundTag root;
                try (var in = new BufferedInputStream(Files.newInputStream(source))) {
                    in.mark(2);
                    boolean gzip = in.read() == 31 && in.read() == 139;
                    in.reset();
                    var limit = NbtAccounter.create(256L << 20);
                    root =
                            gzip
                                    ? NbtIo.readCompressed(in, limit)
                                    : NbtIo.read(new DataInputStream(in), limit);
                }
                if (source.toString().endsWith(".schem"))
                    b.schematic(root.getCompound("Schematic").orElse(root));
                else b.structure(root);
            } else b.tsv(source);
            if (b.count == 0)
                throw new IOException(
                        "No non-air blocks near the camera. Check dimensions, coordinates and"
                            + " --distance.");
            return List.copyOf(b.states);
        }
    }

    private void block(int x, int y, int z, String state, int light) throws IOException {
        if (Math.abs(x - camera.x()) > camera.distance() + 1
                || Math.abs(y - camera.y()) > camera.distance() + 1
                || Math.abs(z - camera.z()) > camera.distance() + 1) return;
        if (state.equals("minecraft:air")
                || state.equals("minecraft:cave_air")
                || state.equals("minecraft:void_air")
                || state.equals("minecraft:structure_void")) return;
        if (++count > 5_000_000)
            throw new IOException("Scene exceeds five million blocks. Reduce --distance.");
        if (states.add(state)) {
            if (state.isBlank()
                    || state.chars().anyMatch(Character::isWhitespace)
                    || state.length() > 2048)
                throw new IOException("Invalid block state: " + state);
            if (states.size() > 65536) throw new IOException("Too many different block states");
        }
        writer.write(x + "\t" + y + "\t" + z + "\t" + state + "\t" + light + "\n");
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

    private static String[] palette(ListTag list) throws IOException {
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
        var blocks = root.getCompound("Blocks").orElse(root);
        var palette = blocks.getCompoundOrEmpty("Palette");
        Map<Integer, String> names = new HashMap<>();
        for (var state : palette.keySet()) names.put(palette.getIntOr(state, -1), state);
        var bytes =
                blocks.getByteArray(blocks == root ? "BlockData" : "Data")
                        .orElseThrow(() -> new IOException("Expected Sponge v2/v3 block data"));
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

    // Open region files strictly read-only. Minecraft's RegionFile constructor can write headers.
    private void region(Path input) throws IOException {
        boolean single = Files.isRegularFile(input);
        Path dir = input;
        if (!single) {
            if (Files.isDirectory(input.resolve("dimensions/minecraft/overworld/region")))
                dir = input.resolve("dimensions/minecraft/overworld/region");
            else if (Files.isDirectory(input.resolve("region"))) dir = input.resolve("region");
        }
        int x0 = chunk(camera.x() - camera.distance()), x1 = chunk(camera.x() + camera.distance());
        int z0 = chunk(camera.z() - camera.distance()), z1 = chunk(camera.z() + camera.distance());
        for (int rx = x0 >> 5; rx <= x1 >> 5; rx++)
            for (int rz = z0 >> 5; rz <= z1 >> 5; rz++) {
                String name = "r." + rx + "." + rz + ".mca";
                if (single && !input.getFileName().toString().equals(name)) continue;
                Path file = single ? input : dir.resolve(name);
                if (!Files.isRegularFile(file)) continue;
                try (var region = new RandomAccessFile(file.toFile(), "r")) {
                    for (int z = Math.max(z0, rz * 32); z <= Math.min(z1, rz * 32 + 31); z++)
                        for (int x = Math.max(x0, rx * 32); x <= Math.min(x1, rx * 32 + 31); x++) {
                            region.seek(4L * ((x & 31) + 32 * (z & 31)));
                            int loc = region.readInt();
                            if (loc == 0) continue;
                            long start = (loc >>> 8) * 4096L;
                            region.seek(start);
                            int len = region.readInt() - 1, kind = region.readUnsignedByte();
                            if (len < 0
                                    || len > (loc & 255) * 4096 - 5
                                    || start + 5 + len > region.length())
                                throw new IOException("Invalid chunk size in " + file);
                            RegionFileVersion version = RegionFileVersion.fromId(kind & 127);
                            if (version == null || version == RegionFileVersion.VERSION_CUSTOM)
                                throw new IOException("Unknown chunk compression " + kind);
                            InputStream raw;
                            if ((kind & 128) != 0)
                                raw =
                                        Files.newInputStream(
                                                file.resolveSibling("c." + x + "." + z + ".mcc"));
                            else {
                                byte[] bytes = new byte[len];
                                region.readFully(bytes);
                                raw = new ByteArrayInputStream(bytes);
                            }
                            try (raw;
                                    var stream =
                                            new DataInputStream(
                                                    new BufferedInputStream(version.wrap(raw)))) {
                                CompoundTag data =
                                        NbtIo.read(stream, NbtAccounter.create(64L << 20));
                                for (Tag tag : data.getListOrEmpty("sections"))
                                    if (tag instanceof CompoundTag section) section(section, x, z);
                            }
                        }
                }
            }
    }

    private static int chunk(double coordinate) {
        return (int) Math.floor(coordinate / 16);
    }

    private void section(CompoundTag s, int x, int z) throws IOException {
        int y = s.getIntOr("Y", 0) * 16;
        if (y + 15 < camera.y() - camera.distance() || y > camera.y() + camera.distance()) return;
        var states = s.getCompoundOrEmpty("block_states");
        var names = palette(states.getListOrEmpty("palette"));
        if (names.length == 0 || names.length == 1 && names[0].equals("minecraft:air")) return;
        long[] data = states.getLongArray("data").orElse(null);
        int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(names.length - 1)),
                per = 64 / bits;
        if (names.length > 1 && (data == null || data.length < Math.ceilDiv(4096, per)))
            throw new IOException("Incomplete section palette at " + x + "," + y + "," + z);
        byte[] lights = s.getByteArray("BlockLight").orElse(null);
        for (int i = 0; i < 4096; i++) {
            int pos =
                    names.length == 1
                            ? 0
                            : (int) (data[i / per] >>> (i % per * bits)) & ((1 << bits) - 1);
            if (pos >= names.length) throw new IOException("Invalid section palette index " + pos);
            int light =
                    lights != null && lights.length == 2048
                            ? (lights[i >> 1] >>> ((i & 1) * 4)) & 15
                            : 0;
            block(x * 16 + (i & 15), y + (i >> 8), z * 16 + ((i >> 4) & 15), names[pos], light);
        }
    }
}
