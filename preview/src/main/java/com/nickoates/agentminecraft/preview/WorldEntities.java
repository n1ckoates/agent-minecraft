package com.nickoates.agentminecraft.preview;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Reads the entities a still picture can show from a saved world or structure: block and item
 * displays, paintings and item frames. Everything is read-only, in world coordinates for saves and
 * local coordinates for structures. Living entities, text displays and the rest are counted and
 * reported, not drawn.
 */
final class WorldEntities {
    /**
     * An item stack as a renderer sees it: the item model definition to use and custom_model_data
     * flag 0.
     */
    record Item(String model, boolean flag) {}

    sealed interface Entity {
        double x();

        double y();

        double z();
    }

    /**
     * A block or item display. Exactly one of {@code blockState} and {@code item} is set.
     *
     * @param transformation 4x4 row-major, translation · left rotation · scale · right rotation
     * @param light block light | sky light &lt;&lt; 4 from a brightness override, or -1 for the
     *     light where it stands
     * @param context the item_display context, such as none or fixed
     */
    record Display(
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            String billboard,
            double[] transformation,
            int light,
            String blockState,
            Item item,
            String context)
            implements Entity {}

    /**
     * @param facing the direction its front looks, as 0..5 down, up, north, south, west, east
     */
    record Painting(double x, double y, double z, String variant, int facing) implements Entity {}

    /**
     * @param facing as for paintings; @param rotation 0..7 eighths of a turn
     */
    record Frame(
            double x,
            double y,
            double z,
            int facing,
            Item item,
            int rotation,
            boolean invisible,
            boolean glow)
            implements Entity {}

    private static final int[] FROM_2D = {3, 4, 2, 5}; // south, west, north, east

    private final WorldView view;
    private final List<Entity> found = new ArrayList<>();
    private final Map<String, Integer> skipped = new TreeMap<>();

    private WorldEntities(WorldView view) {
        this.view = view;
    }

    /**
     * Entities within {@code view.distance()} of the camera, horizontally, matching the block
     * scene. Sources without entities (block lists, schematics) give none. Unsupported kinds are
     * summarised on stderr.
     */
    static List<Entity> read(Path source, WorldView view) throws IOException {
        WorldEntities w = new WorldEntities(view);
        String name = source.getFileName() == null ? "" : source.getFileName().toString();
        if (Files.isDirectory(source) || name.endsWith(".mca")) w.region(source);
        else if (name.endsWith(".nbt")) w.structure(read(source));
        if (!w.skipped.isEmpty()) System.err.println("preview: entities not drawn: " + w.skipped);
        if (!w.found.isEmpty())
            System.err.printf("preview: %d entities in range%n", w.found.size());
        return List.copyOf(w.found);
    }

    /** Block states the baker must also prepare: block displays and item frame models. */
    static List<String> blockStates(List<Entity> entities) {
        TreeSet<String> out = new TreeSet<>();
        for (Entity e : entities) {
            if (e instanceof Display d && d.blockState() != null) out.add(d.blockState());
            if (e instanceof Frame f && !f.invisible()) out.add(frameState(f));
        }
        return List.copyOf(out);
    }

    static String frameState(Frame f) {
        boolean map = f.item() != null && ItemModels.bare(f.item().model()).equals("filled_map");
        return "minecraft:" + (f.glow() ? "glow_item_frame" : "item_frame") + "[map=" + map + "]";
    }

    private static CompoundTag read(Path file) throws IOException {
        try (var in = new BufferedInputStream(Files.newInputStream(file))) {
            in.mark(2);
            boolean gzip = in.read() == 31 && in.read() == 139;
            in.reset();
            var limit = NbtAccounter.create(256L << 20);
            return gzip
                    ? NbtIo.readCompressed(in, limit)
                    : NbtIo.read(new DataInputStream(in), limit);
        }
    }

    // ---------------------------------------------------------------- sources

    private void structure(CompoundTag root) {
        for (Tag t : root.getListOrEmpty("entities")) {
            if (!(t instanceof CompoundTag e)) continue;
            ListTag pos = e.getListOrEmpty("pos");
            if (pos.size() != 3) continue;
            entity(
                    e.getCompoundOrEmpty("nbt"),
                    pos.getDoubleOr(0, 0),
                    pos.getDoubleOr(1, 0),
                    pos.getDoubleOr(2, 0));
        }
    }

    /**
     * Entity chunks live beside the block regions, in an {@code entities} folder holding the same
     * r.X.Z.mca names.
     */
    private void region(Path input) throws IOException {
        boolean single = Files.isRegularFile(input);
        Path dir;
        if (single) dir = sibling(input.toAbsolutePath().getParent());
        else if (Files.isDirectory(input.resolve("dimensions/minecraft/overworld/entities")))
            dir = input.resolve("dimensions/minecraft/overworld/entities");
        else if (Files.isDirectory(input.resolve("entities"))) dir = input.resolve("entities");
        else dir = sibling(input.toAbsolutePath());
        if (dir == null || !Files.isDirectory(dir)) return;
        int x0 = chunk(view.x() - view.distance()), x1 = chunk(view.x() + view.distance());
        int z0 = chunk(view.z() - view.distance()), z1 = chunk(view.z() + view.distance());
        for (int rx = x0 >> 5; rx <= x1 >> 5; rx++)
            for (int rz = z0 >> 5; rz <= z1 >> 5; rz++) {
                String name = "r." + rx + "." + rz + ".mca";
                if (single && !input.getFileName().toString().equals(name)) continue;
                Path file = dir.resolve(name);
                if (Files.isRegularFile(file)) regionFile(file, x0, x1, z0, z1);
            }
    }

    private static Path sibling(Path regionDir) {
        if (regionDir == null) return null;
        if (regionDir.getFileName() != null
                && regionDir.getFileName().toString().equals("entities")) return regionDir;
        return regionDir.resolveSibling("entities");
    }

    private static int chunk(double coordinate) {
        return (int) Math.floor(coordinate / 16);
    }

    private void regionFile(Path file, int x0, int x1, int z0, int z1) throws IOException {
        try (var region = new RandomAccessFile(file.toFile(), "r")) {
            int rx = Integer.parseInt(file.getFileName().toString().split("\\.")[1]);
            int rz = Integer.parseInt(file.getFileName().toString().split("\\.")[2]);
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
                        CompoundTag data = NbtIo.read(stream, NbtAccounter.create(64L << 20));
                        for (Tag t : data.getListOrEmpty("Entities"))
                            if (t instanceof CompoundTag e) entity(e, Double.NaN, 0, 0);
                    }
                }
        }
    }

    // ---------------------------------------------------------------- entities

    /** One entity and its passengers. A NaN x means the entity's own Pos holds its place. */
    private void entity(CompoundTag e, double x, double y, double z) {
        if (Double.isNaN(x)) {
            ListTag pos = e.getListOrEmpty("Pos");
            if (pos.size() != 3) return;
            x = pos.getDoubleOr(0, 0);
            y = pos.getDoubleOr(1, 0);
            z = pos.getDoubleOr(2, 0);
        }
        for (Tag t : e.getListOrEmpty("Passengers"))
            if (t instanceof CompoundTag p) entity(p, Double.NaN, 0, 0);
        String id = ItemModels.bare(e.getStringOr("id", "unknown"));
        // Shared reads enclose multiple cameras in a box. Each scene applies its own radial cutoff.
        double dx = Math.floor(x) + .5 - view.x(),
                dy = Math.floor(y) + .5 - view.y(),
                dz = Math.floor(z) + .5 - view.z();
        if (Math.max(Math.abs(dx), Math.abs(dz)) > view.distance() + 1
                || Math.abs(dy) > view.distance() + 1) return;
        Entity made =
                switch (id) {
                    case "block_display", "item_display" ->
                            display(e, x, y, z, id.equals("block_display"));
                    case "painting" ->
                            new Painting(
                                    x,
                                    y,
                                    z,
                                    e.getStringOr("variant", "minecraft:kebab"),
                                    FROM_2D[Math.floorMod(e.getByteOr("facing", (byte) 0), 4)]);
                    case "item_frame", "glow_item_frame" ->
                            new Frame(
                                    x,
                                    y,
                                    z,
                                    Math.floorMod(e.getByteOr("Facing", (byte) 0), 6),
                                    item(e.getCompound("Item").orElse(null)),
                                    Math.floorMod(e.getByteOr("ItemRotation", (byte) 0), 8),
                                    e.getBooleanOr("Invisible", false),
                                    id.equals("glow_item_frame"));
                    default -> null;
                };
        if (made == null) skipped.merge(id, 1, Integer::sum);
        else found.add(made);
    }

    private Entity display(CompoundTag e, double x, double y, double z, boolean block) {
        String state = null;
        Item item = null;
        if (block) {
            state = blockState(e.get("block_state"));
            if (state == null || state.endsWith(":air")) return null;
        } else {
            item = item(e.getCompound("item").orElse(null));
            if (item == null) return null;
        }
        ListTag rotation = e.getListOrEmpty("Rotation");
        CompoundTag brightness = e.getCompound("brightness").orElse(null);
        int light =
                brightness == null
                        ? -1
                        : Math.clamp(brightness.getIntOr("block", 0), 0, 15)
                                | Math.clamp(brightness.getIntOr("sky", 0), 0, 15) << 4;
        return new Display(
                x,
                y,
                z,
                rotation.getFloatOr(0, 0),
                rotation.getFloatOr(1, 0),
                e.getStringOr("billboard", "fixed"),
                transformation(e.get("transformation")),
                light,
                state,
                item,
                e.getStringOr("item_display", "none"));
    }

    /** Older saves store a Name and Properties compound; newer ones may store the state as text. */
    private static String blockState(Tag tag) {
        if (tag == null) return null;
        if (tag.asString().isPresent()) return tag.asString().get();
        if (!(tag instanceof CompoundTag c)) return null;
        String name = c.getStringOr("Name", null);
        if (name == null) return null;
        CompoundTag props = c.getCompoundOrEmpty("Properties");
        if (props.isEmpty()) return name;
        var entries = new StringJoiner(",", "[", "]");
        for (String key : new TreeSet<>(props.keySet()))
            entries.add(key + "=" + props.getStringOr(key, ""));
        return name + entries;
    }

    private static Item item(CompoundTag stack) {
        if (stack == null) return null;
        String id = stack.getStringOr("id", "minecraft:air");
        if (ItemModels.bare(id).equals("air") || stack.getIntOr("count", 1) <= 0) return null;
        CompoundTag components = stack.getCompoundOrEmpty("components");
        String model =
                components
                        .getString("minecraft:item_model")
                        .or(() -> components.getString("item_model"))
                        .orElse(id);
        CompoundTag data =
                components
                        .getCompound("minecraft:custom_model_data")
                        .or(() -> components.getCompound("custom_model_data"))
                        .orElse(new CompoundTag());
        ListTag flags = data.getListOrEmpty("flags");
        boolean flag = !flags.isEmpty() && flags.get(0).asBoolean().orElse(false);
        return new Item(model, flag);
    }

    /** A transformation compound, or sixteen numbers in row-major order. */
    static double[] transformation(Tag tag) {
        if (tag instanceof ListTag list && list.size() == 16) {
            double[] m = new double[16];
            for (int i = 0; i < 16; i++) m[i] = list.getFloatOr(i, 0);
            return m;
        }
        CompoundTag t = tag instanceof CompoundTag c ? c : new CompoundTag();
        double[] move = vector(t.get("translation"), 0), size = vector(t.get("scale"), 1);
        return ItemModels.multiply(
                ItemModels.multiply(
                        ItemModels.translate(move[0], move[1], move[2]),
                        quaternion(t.get("left_rotation"))),
                ItemModels.multiply(
                        ItemModels.scale(size[0], size[1], size[2]),
                        quaternion(t.get("right_rotation"))));
    }

    private static double[] vector(Tag tag, double fallback) {
        double[] v = {fallback, fallback, fallback};
        if (tag instanceof ListTag list && list.size() == 3)
            for (int i = 0; i < 3; i++) v[i] = number(list.get(i), fallback);
        return v;
    }

    private static double number(Tag tag, double fallback) {
        return tag == null ? fallback : tag.asDouble().orElse(fallback);
    }

    /** [x, y, z, w], or an angle in radians about an axis. */
    static double[] quaternion(Tag tag) {
        double x = 0, y = 0, z = 0, w = 1;
        if (tag instanceof ListTag q && q.size() == 4) {
            x = number(q.get(0), 0);
            y = number(q.get(1), 0);
            z = number(q.get(2), 0);
            w = number(q.get(3), 1);
        } else if (tag instanceof CompoundTag c) {
            double half = number(c.get("angle"), 0) / 2;
            double[] axis = vector(c.get("axis"), 0);
            double length = Math.sqrt(axis[0] * axis[0] + axis[1] * axis[1] + axis[2] * axis[2]);
            if (length > 0) {
                double s = Math.sin(half) / length;
                x = axis[0] * s;
                y = axis[1] * s;
                z = axis[2] * s;
                w = Math.cos(half);
            }
        }
        double n = Math.sqrt(x * x + y * y + z * z + w * w);
        if (n == 0) return ItemModels.identity();
        x /= n;
        y /= n;
        z /= n;
        w /= n;
        return new double[] {
            1 - 2 * (y * y + z * z),
            2 * (x * y - z * w),
            2 * (x * z + y * w),
            0,
            2 * (x * y + z * w),
            1 - 2 * (x * x + z * z),
            2 * (y * z - x * w),
            0,
            2 * (x * z - y * w),
            2 * (y * z + x * w),
            1 - 2 * (x * x + y * y),
            0,
            0,
            0,
            0,
            1
        };
    }
}
