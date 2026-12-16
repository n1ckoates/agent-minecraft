package com.nickoates.agentminecraft.preview;

import com.google.gson.*;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;

/**
 * Reads Minecraft saves for the Go preview. Takes one JSON request on stdin and writes one JSON
 * result to stdout, or {@code {"error": ...}} to stderr with exit status 1. Never writes to the
 * input.
 *
 * <ul>
 *   <li>{@code {"op":"read","input":IN,"tsv":OUT,"view":{"x","y","z","distance"}}} writes the
 *       blocks near a camera to OUT as x, y, z, state and light rows and returns {@code states},
 *       the drawable {@code entities} with a lower-case {@code kind}, the extra {@code
 *       entityStates} they need, and {@code skipped} counts of other entity ids.
 *   <li>{@code {"op":"scan","input":IN,"box":[x0,y0,z0,x1,y1,z1],"tsv":OUT}} writes the blocks in
 *       an inclusive box to OUT when it is given, and returns whether the input is a saved {@code
 *       world}, the {@code chunks} it stores in range as {@code "X,Z": status}, an export's stored
 *       {@code size} and the X, Z {@code extent} of the blocks found.
 *   <li>{@code {"op":"cell","input":IN,"x","y","z"}} reads one saved world position: {@code chunk}
 *       is null when the chunk is not stored, otherwise its {@code status}, the Y of each {@code
 *       sections} entry with blocks and, inside such a section, the {@code stored} state, {@code
 *       blockLight}, {@code skyLight}, {@code biome} and matching {@code blockEntities}.
 * </ul>
 */
public final class SaveWorker {
    /** The camera position and radius a read covers. */
    record Area(double x, double y, double z, double distance) {}

    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();

    private SaveWorker() {}

    public static void main(String[] args) {
        try {
            JsonObject request =
                    JsonParser.parseReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))
                            .getAsJsonObject();
            System.out.println(GSON.toJson(run(request)));
        } catch (Exception e) {
            if (Boolean.getBoolean("preview.debug")) e.printStackTrace();
            JsonObject error = new JsonObject();
            error.addProperty("error", Objects.toString(e.getMessage(), e.toString()));
            System.err.println(error);
            System.exit(1);
        }
    }

    static JsonObject run(JsonObject request) throws IOException {
        String op = string(request, "op");
        Path input = path(string(request, "input"));
        if (!Files.exists(input)) throw new IOException("Missing input: " + input);
        return switch (op) {
            case "read" -> read(input, request);
            case "scan" -> scan(input, request);
            case "cell" ->
                    cell(
                            input,
                            integer(request, "x"),
                            integer(request, "y"),
                            integer(request, "z"));
            default -> throw new IllegalArgumentException("Unknown save worker op: " + op);
        };
    }

    private static JsonObject read(Path input, JsonObject request) throws IOException {
        if (!request.has("view")) throw new IllegalArgumentException("read needs a view");
        Area view = GSON.fromJson(request.get("view"), Area.class);
        var found = WorldEntities.read(input, view);
        var states = Blocks.read(input, path(string(request, "tsv")), view);
        JsonObject result = new JsonObject();
        result.add("states", GSON.toJsonTree(states));
        JsonArray entities = new JsonArray();
        for (var entity : found.entities()) entities.add(entity(entity));
        result.add("entities", entities);
        result.add("entityStates", GSON.toJsonTree(WorldEntities.blockStates(found.entities())));
        result.add("skipped", GSON.toJsonTree(found.skipped()));
        return result;
    }

    /** An entity record's components, after its kind. */
    static JsonObject entity(WorldEntities.Entity entity) {
        JsonObject out = new JsonObject();
        out.addProperty(
                "kind",
                switch (entity) {
                    case WorldEntities.Display d -> "display";
                    case WorldEntities.Painting p -> "painting";
                    case WorldEntities.Frame f -> "frame";
                });
        for (var field : GSON.toJsonTree(entity).getAsJsonObject().entrySet())
            out.add(field.getKey(), field.getValue());
        return out;
    }

    private static JsonObject scan(Path input, JsonObject request) throws IOException {
        JsonArray box = request.getAsJsonArray("box");
        if (box == null || box.size() != 6)
            throw new IllegalArgumentException("scan needs box [x0,y0,z0,x1,y1,z1]");
        int[] b = new int[6];
        for (int i = 0; i < 6; i++) b[i] = box.get(i).getAsInt();
        int[] extent = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        Writer out =
                request.has("tsv") && !request.get("tsv").isJsonNull()
                        ? Files.newBufferedWriter(path(string(request, "tsv")))
                        : null;
        Blocks.Coverage coverage;
        try (out) {
            coverage =
                    Blocks.scan(
                            input,
                            b[0],
                            b[1],
                            b[2],
                            b[3],
                            b[4],
                            b[5],
                            (x, y, z, state, light) -> {
                                extent[0] = Math.min(extent[0], x);
                                extent[1] = Math.min(extent[1], z);
                                extent[2] = Math.max(extent[2], x);
                                extent[3] = Math.max(extent[3], z);
                                if (out != null)
                                    out.write(
                                            x + "\t" + y + "\t" + z + "\t" + state + "\t" + light
                                                    + "\n");
                            });
        }
        JsonObject result = new JsonObject();
        result.addProperty("world", coverage.world());
        JsonObject chunks = new JsonObject();
        for (Map.Entry<Long, String> chunk : coverage.chunks().entrySet())
            chunks.addProperty(
                    (int) (chunk.getKey() >> 32) + "," + chunk.getKey().intValue(),
                    chunk.getValue());
        result.add("chunks", chunks);
        if (coverage.size() != null) result.add("size", GSON.toJsonTree(coverage.size()));
        if (extent[0] <= extent[2]) result.add("extent", GSON.toJsonTree(extent));
        return result;
    }

    private static JsonObject cell(Path input, int x, int y, int z) throws IOException {
        int cx = x >> 4, cz = z >> 4;
        JsonObject result = new JsonObject();
        CompoundTag data = Blocks.chunk(input, cx, cz);
        if (data == null) {
            result.add("chunk", JsonNull.INSTANCE);
            return result;
        }
        JsonObject chunk = new JsonObject();
        result.add("chunk", chunk);
        chunk.addProperty(
                "status", data.getString("status").or(() -> data.getString("Status")).orElse(""));
        JsonArray sections = new JsonArray();
        CompoundTag section = null;
        for (Tag tag : data.getListOrEmpty("sections"))
            if (tag instanceof CompoundTag s && s.contains("block_states")) {
                int sy = s.getIntOr("Y", 0);
                sections.add(sy);
                if (sy == y >> 4) section = s;
            }
        chunk.add("sections", sections);
        if (section == null) return result;
        int i = (y & 15) << 8 | (z & 15) << 4 | (x & 15);
        String[] names = Blocks.sectionPalette(section);
        if (names.length == 0)
            throw new IOException("Empty block palette in chunk " + cx + "," + cz);
        int[] index =
                Blocks.indices(
                        section.getCompoundOrEmpty("block_states"),
                        names.length,
                        x + "," + y + "," + z);
        chunk.addProperty("stored", names[index == null ? 0 : index[i]]);
        chunk.add("blockLight", nibble(section, "BlockLight", i));
        chunk.add("skyLight", nibble(section, "SkyLight", i));
        String biome = biome(section, x, y, z);
        if (biome != null) chunk.addProperty("biome", biome);
        JsonArray entities = new JsonArray();
        for (Tag tag : data.getListOrEmpty("block_entities"))
            if (tag instanceof CompoundTag e
                    && e.getIntOr("x", 0) == x
                    && e.getIntOr("y", 0) == y
                    && e.getIntOr("z", 0) == z) {
                JsonObject entity = new JsonObject();
                entity.addProperty("id", e.getStringOr("id", ""));
                entity.addProperty("snbt", e.toString());
                entities.add(entity);
            }
        chunk.add("blockEntities", entities);
        return result;
    }

    private static JsonElement nibble(CompoundTag section, String key, int i) {
        byte[] bytes = section.getByteArray(key).orElse(null);
        if (bytes == null || bytes.length != 2048) return JsonNull.INSTANCE;
        return new JsonPrimitive((bytes[i >> 1] >>> ((i & 1) * 4)) & 15);
    }

    private static String biome(CompoundTag section, int x, int y, int z) {
        var biomes = section.getCompoundOrEmpty("biomes");
        var palette = biomes.getListOrEmpty("palette");
        if (palette.isEmpty()) return null;
        int i = ((y & 15) >> 2) << 4 | ((z & 15) >> 2) << 2 | (x & 15) >> 2, pos = 0;
        if (palette.size() > 1) {
            long[] data = biomes.getLongArray("data").orElse(null);
            int bits = 32 - Integer.numberOfLeadingZeros(palette.size() - 1), per = 64 / bits;
            if (data == null || data.length < Math.ceilDiv(64, per)) return null;
            pos = (int) (data[i / per] >>> (i % per * bits)) & ((1 << bits) - 1);
        }
        return pos < palette.size() ? palette.getString(pos).orElse(null) : null;
    }

    private static String string(JsonObject request, String key) {
        JsonElement value = request.get(key);
        if (value == null || !value.isJsonPrimitive())
            throw new IllegalArgumentException("Save worker request needs " + key);
        return value.getAsString();
    }

    private static int integer(JsonObject request, String key) {
        JsonElement value = request.get(key);
        if (value == null || !value.isJsonPrimitive())
            throw new IllegalArgumentException("Save worker request needs " + key);
        return value.getAsInt();
    }

    private static Path path(String value) {
        return Path.of(value).toAbsolutePath().normalize();
    }
}
