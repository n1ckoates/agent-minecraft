package com.nickoates.agentminecraft.preview;

import com.google.gson.*;

import net.minecraft.nbt.*;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.List;

import javax.imageio.ImageIO;

/**
 * Read-only questions about saved blocks: the exact stored state at one position, and top-down
 * floor plans of one layer. Saved worlds use absolute coordinates; exports use their own.
 */
final class Inspection {
    static final String HELP =
            """
              inspect INPUT X Y Z   exact stored block state, light, biome and block entity
              slice INPUT --y Y --out OUT.png [--from X,Z --to X,Z | --center X,Z --radius R]
                    [--depth 8] [--scale 1..64] [--pack DIR_OR_ZIP]
                    Top-down plan of layer Y, north up. Air shows what is up to --depth below.
            """;

    private static final int MAX_COLUMNS = 2048, MAX_SIDE = 16384, AUTO_SIDE = 4096;
    private static final int VOID = 0x15171c, HATCH_A = 0x3b3442, HATCH_B = 0x24202a;
    private static final int MARGIN_LEFT = 52, MARGIN_TOP = 46, MARGIN = 10;

    private Inspection() {}

    /** Parses and runs one command. {@code args[0]} is inspect or slice. */
    static JsonObject run(String[] args) throws Exception {
        if (args.length == 0) throw new IllegalArgumentException(HELP);
        List<String> positional = new ArrayList<>();
        Map<String, String> options = new LinkedHashMap<>();
        for (int i = 1; i < args.length; i++) {
            String arg = args[i];
            // Negative coordinates are positional values, not options.
            if (!arg.startsWith("--")) {
                positional.add(arg);
                continue;
            }
            if (++i == args.length)
                throw new IllegalArgumentException("Missing value after " + arg);
            if (options.put(arg.substring(2), args[i]) != null)
                throw new IllegalArgumentException("Duplicate " + arg);
        }
        return switch (args[0]) {
            case "inspect" -> inspect(positional, options);
            case "slice" -> slice(positional, options);
            default -> throw new IllegalArgumentException(HELP);
        };
    }

    // ---------------------------------------------------------------- inspect

    private static JsonObject inspect(List<String> positional, Map<String, String> options)
            throws IOException {
        if (positional.size() != 4)
            throw new IllegalArgumentException("inspect needs INPUT X Y Z\n" + HELP);
        if (!options.isEmpty())
            throw new IllegalArgumentException(
                    "Unknown option for inspect: --" + options.keySet().iterator().next());
        Path input = input(positional.getFirst());
        int x = integer(positional.get(1), "X"),
                y = integer(positional.get(2), "Y"),
                z = integer(positional.get(3), "Z");
        JsonObject result = new JsonObject();
        result.addProperty("command", "inspect");
        result.addProperty("input", input.toString());
        result.addProperty("x", x);
        result.addProperty("y", y);
        result.addProperty("z", z);
        if (Files.isDirectory(input) || input.toString().endsWith(".mca"))
            inspectWorld(input, x, y, z, result);
        else inspectExport(input, x, y, z, result);
        return result;
    }

    private static void inspectWorld(Path input, int x, int y, int z, JsonObject result)
            throws IOException {
        int cx = x >> 4, cz = z >> 4;
        String region = "r." + (cx >> 5) + "." + (cz >> 5) + ".mca";
        JsonObject chunk = new JsonObject();
        chunk.addProperty("x", cx);
        chunk.addProperty("z", cz);
        chunk.addProperty("region", region);
        result.add("chunk", chunk);
        Path file =
                Files.isRegularFile(input) ? input : Blocks.regionDirectory(input).resolve(region);
        CompoundTag data = Blocks.chunk(input, cx, cz);
        if (data == null) {
            absent(
                    result,
                    !Files.isRegularFile(file) || !file.getFileName().toString().equals(region)
                            ? "region file " + region + " is not in the input"
                            : "chunk " + cx + "," + cz + " is not saved");
            return;
        }
        String status = data.getString("status").or(() -> data.getString("Status")).orElse("");
        chunk.addProperty("status", status);
        if (!status.isEmpty() && !status.equals("minecraft:full"))
            result.addProperty(
                    "warning", "chunk is not fully generated; blocks may change when it loads");
        CompoundTag section = null;
        int lowest = Integer.MAX_VALUE, highest = Integer.MIN_VALUE;
        for (Tag tag : data.getListOrEmpty("sections"))
            if (tag instanceof CompoundTag s && s.contains("block_states")) {
                int sy = s.getIntOr("Y", 0);
                lowest = Math.min(lowest, sy * 16);
                highest = Math.max(highest, sy * 16 + 15);
                if (sy == y >> 4) section = s;
            }
        if (section == null) {
            absent(
                    result,
                    lowest > highest
                            ? "chunk has no block sections"
                            : "Y is outside the saved block sections ("
                                    + lowest
                                    + " to "
                                    + highest
                                    + ")");
            return;
        }
        int i = (y & 15) << 8 | (z & 15) << 4 | x & 15;
        String[] names = Blocks.sectionPalette(section);
        if (names.length == 0)
            throw new IOException("Empty block palette in chunk " + cx + "," + cz);
        int[] index =
                Blocks.indices(
                        section.getCompoundOrEmpty("block_states"),
                        names.length,
                        x + "," + y + "," + z);
        state(result, names[index == null ? 0 : index[i]]);
        JsonObject light = new JsonObject();
        light.add("block", nibble(section, "BlockLight", i));
        light.add("sky", nibble(section, "SkyLight", i));
        result.add("light", light);
        String biome = biome(section, x, y, z);
        if (biome != null) result.addProperty("biome", biome);
        for (Tag tag : data.getListOrEmpty("block_entities"))
            if (tag instanceof CompoundTag e
                    && e.getIntOr("x", 0) == x
                    && e.getIntOr("y", 0) == y
                    && e.getIntOr("z", 0) == z) result.add("blockEntity", entity(e));
    }

    private static void inspectExport(Path input, int x, int y, int z, JsonObject result)
            throws IOException {
        String[] found = new String[1];
        var coverage =
                Blocks.scan(
                        input, x, y, z, x, y, z, (bx, by, bz, state, light) -> found[0] = state);
        int[] size = coverage.size();
        if (size != null
                && (x < 0 || y < 0 || z < 0 || x >= size[0] || y >= size[1] || z >= size[2])) {
            absent(
                    result,
                    "outside the export's "
                            + size[0]
                            + "x"
                            + size[1]
                            + "x"
                            + size[2]
                            + " bounds from 0,0,0");
            return;
        }
        String fallback =
                input.toString().endsWith(".nbt") ? "minecraft:structure_void" : "minecraft:air";
        state(result, found[0] != null ? found[0] : fallback);
        if (found[0] == null && input.toString().endsWith(".tsv"))
            result.addProperty("note", "not listed in the TSV, so treated as air");
    }

    private static void absent(JsonObject result, String reason) {
        result.addProperty("status", "absent");
        result.add("state", JsonNull.INSTANCE);
        result.addProperty("reason", reason);
    }

    /** Reports the stored text and the full state, filling properties a palette may omit. */
    private static void state(JsonObject result, String stored) throws IOException {
        int open = stored.indexOf('[');
        String block = open < 0 ? stored : stored.substring(0, open);
        Map<String, String> given = new TreeMap<>(), all = new TreeMap<>();
        if (open >= 0) {
            if (!stored.endsWith("]")) throw new IOException("Malformed block state: " + stored);
            given.putAll(pairs(stored.substring(open + 1, stored.length() - 1)));
        }
        if (block.startsWith("minecraft:"))
            all.putAll(pairs(defaults().getProperty(block.substring(10), "")));
        all.putAll(given);
        var joined = new StringJoiner(",", "[", "]");
        all.forEach((k, v) -> joined.add(k + "=" + v));
        String state = all.isEmpty() ? block : block + joined;
        result.addProperty("status", Blocks.air(stored) ? "air" : "block");
        result.addProperty("state", state);
        if (!state.equals(stored)) result.addProperty("stored", stored);
        result.addProperty("block", block);
        JsonObject properties = new JsonObject();
        all.forEach(properties::addProperty);
        result.add("properties", properties);
        JsonArray defaulted = new JsonArray();
        all.keySet().stream().filter(k -> !given.containsKey(k)).forEach(defaulted::add);
        if (!defaulted.isEmpty()) result.add("defaulted", defaulted);
    }

    private static Map<String, String> pairs(String text) {
        Map<String, String> out = new TreeMap<>();
        for (String pair : text.split(",")) {
            int eq = pair.indexOf('=');
            if (eq > 0) out.put(pair.substring(0, eq), pair.substring(eq + 1));
        }
        return out;
    }

    private static Properties defaults;

    private static synchronized Properties defaults() throws IOException {
        if (defaults == null) {
            var loaded = new Properties();
            try (var in = Inspection.class.getResourceAsStream("/defaults.properties")) {
                if (in == null)
                    throw new IOException("Missing defaults.properties. Run ./gradlew installDist");
                loaded.load(in);
            }
            defaults = loaded;
        }
        return defaults;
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

    private static JsonObject entity(CompoundTag tag) {
        JsonObject out = new JsonObject();
        out.addProperty("id", tag.getStringOr("id", ""));
        out.addProperty("snbt", tag.toString());
        return out;
    }

    // ---------------------------------------------------------------- slice

    private record Box(int x0, int z0, int x1, int z1) {
        int width() {
            return x1 - x0 + 1;
        }

        int depth() {
            return z1 - z0 + 1;
        }
    }

    private static JsonObject slice(List<String> positional, Map<String, String> options)
            throws Exception {
        if (positional.size() != 1)
            throw new IllegalArgumentException("slice needs INPUT --y Y --out OUT.png\n" + HELP);
        Path input = input(positional.getFirst());
        String y0 = options.remove("y"), out0 = options.remove("out");
        if (y0 == null || out0 == null)
            throw new IllegalArgumentException("slice needs --y Y and --out OUT.png");
        int y = integer(y0, "--y");
        Path out = Path.of(out0).toAbsolutePath().normalize();
        if (!out.toString().endsWith(".png")) throw new IOException("Specify a .png output file");
        if (out.equals(input)) throw new IOException("Input and output must differ");
        int depth = bounded(options.remove("depth"), 8, 0, 64, "--depth");
        String scaleText = options.remove("scale");
        Path pack = options.containsKey("pack") ? input(options.remove("pack")) : null;
        Box requested = box(options);
        if (!options.isEmpty())
            throw new IllegalArgumentException(
                    "Unknown option for slice: --" + options.keySet().iterator().next());

        boolean world = Files.isDirectory(input) || input.toString().endsWith(".mca");
        Box box = requested != null ? requested : automatic(input, world, y);
        if (box.width() > MAX_COLUMNS || box.depth() > MAX_COLUMNS)
            throw new IllegalArgumentException(
                    "Slice area "
                            + box.width()
                            + "x"
                            + box.depth()
                            + " is too large; narrow it with --from X,Z --to X,Z (at most "
                            + MAX_COLUMNS
                            + " per side)");
        int scale =
                scaleText != null
                        ? bounded(scaleText, 16, 1, 64, "--scale")
                        : Math.clamp(AUTO_SIDE / Math.max(box.width(), box.depth()), 1, 16);
        if ((long) box.width() * scale > MAX_SIDE || (long) box.depth() * scale > MAX_SIDE)
            throw new IllegalArgumentException(
                    "Image would exceed " + MAX_SIDE + " px; lower --scale");

        // Layer 0 is the cut at Y; layer d is d blocks below it.
        int layers = depth + 1, w = box.width(), d = box.depth();
        int[] cells = new int[layers * w * d];
        List<String> states = new ArrayList<>();
        Map<String, Integer> ids = new HashMap<>();
        var coverage =
                Blocks.scan(
                        input,
                        box.x0,
                        y - depth,
                        box.z0,
                        box.x1,
                        y,
                        box.z1,
                        (bx, by, bz, state, light) -> {
                            Integer id = ids.get(state);
                            if (id == null) {
                                states.add(state);
                                ids.put(state, id = states.size());
                            }
                            cells[((y - by) * d + (bz - box.z0)) * w + bx - box.x0] = id;
                        });
        boolean[] absent = new boolean[w * d];
        Map<String, Integer> partial = new TreeMap<>();
        int absentChunks = 0;
        if (coverage.world()) {
            for (int cz = box.z0 >> 4; cz <= box.z1 >> 4; cz++)
                for (int cx = box.x0 >> 4; cx <= box.x1 >> 4; cx++) {
                    String status = coverage.chunks().get(Blocks.chunkKey(cx, cz));
                    if (status != null) {
                        if (!status.isEmpty() && !status.equals("minecraft:full"))
                            partial.merge(status, 1, Integer::sum);
                        continue;
                    }
                    absentChunks++;
                    for (int z = Math.max(box.z0, cz * 16);
                            z <= Math.min(box.z1, cz * 16 + 15);
                            z++)
                        for (int x = Math.max(box.x0, cx * 16);
                                x <= Math.min(box.x1, cx * 16 + 15);
                                x++) absent[(z - box.z0) * w + x - box.x0] = true;
                }
        } else if (coverage.size() != null) {
            int[] size = coverage.size();
            for (int z = box.z0; z <= box.z1; z++)
                for (int x = box.x0; x <= box.x1; x++)
                    absent[(z - box.z0) * w + x - box.x0] =
                            x < 0 || z < 0 || x >= size[0] || z >= size[2] || y < 0 || y >= size[1];
        }

        Baked baked;
        try (var assets = new Assets(Main.CLIENT, pack)) {
            baked = Baker.bake(assets, states);
        }
        Baked.State[] byId = new Baked.State[states.size() + 1];
        for (int i = 0; i < states.size(); i++) byId[i + 1] = baked.states().get(states.get(i));

        Plan plan = new Plan(baked, byId, cells, absent, box, y, layers, scale);
        BufferedImage image = plan.draw(depth);
        Files.createDirectories(out.toAbsolutePath().getParent());
        if (!ImageIO.write(image, "png", out.toFile())) throw new IOException("No PNG writer");

        JsonObject result = new JsonObject();
        result.addProperty("command", "slice");
        result.addProperty("input", input.toString());
        result.addProperty("output", out.toString());
        result.addProperty("width", image.getWidth());
        result.addProperty("height", image.getHeight());
        result.addProperty("y", y);
        result.addProperty("depth", depth);
        result.addProperty("scale", scale);
        JsonObject bounds = new JsonObject();
        bounds.addProperty("from", box.x0 + "," + box.z0);
        bounds.addProperty("to", box.x1 + "," + box.z1);
        result.add("bounds", bounds);
        result.addProperty(
                "plot",
                "north up, east right; plot origin at " + MARGIN_LEFT + "," + MARGIN_TOP + " px");
        result.addProperty("coordinates", world ? "absolute" : "export-local");
        result.addProperty("states", states.size());
        JsonObject columns = new JsonObject();
        columns.addProperty("cut", plan.cut);
        columns.addProperty("below", plan.below);
        columns.addProperty("empty", plan.empty);
        columns.addProperty("absent", plan.missing);
        result.add("columns", columns);
        if (coverage.world()) result.addProperty("absentChunks", absentChunks);
        if (!partial.isEmpty()) {
            JsonObject p = new JsonObject();
            partial.forEach(p::addProperty);
            result.add("partialChunks", p);
        }
        result.add("layer", plan.layerCounts(states, 12));
        return result;
    }

    private static Box box(Map<String, String> options) {
        String from = options.remove("from"), to = options.remove("to");
        String center = options.remove("center"), radius = options.remove("radius");
        if (from != null || to != null) {
            if (from == null || to == null || center != null || radius != null)
                throw new IllegalArgumentException(
                        "Use --from X,Z with --to X,Z, or --center with --radius");
            int[] a = pair(from, "--from"), b = pair(to, "--to");
            return new Box(
                    Math.min(a[0], b[0]),
                    Math.min(a[1], b[1]),
                    Math.max(a[0], b[0]),
                    Math.max(a[1], b[1]));
        }
        if (center != null || radius != null) {
            if (center == null || radius == null)
                throw new IllegalArgumentException("--center X,Z needs --radius R");
            int[] c = pair(center, "--center");
            int r = bounded(radius, 0, 0, MAX_COLUMNS / 2 - 1, "--radius");
            return new Box(c[0] - r, c[1] - r, c[0] + r, c[1] + r);
        }
        return null;
    }

    /** The blocks at the cut, padded by two; for exports, their stored extent. */
    private static Box automatic(Path input, boolean world, int y) throws IOException {
        int[] lo = {Integer.MAX_VALUE, Integer.MAX_VALUE},
                hi = {Integer.MIN_VALUE, Integer.MIN_VALUE};
        Blocks.Sink extent =
                (x, by, z, state, light) -> {
                    lo[0] = Math.min(lo[0], x);
                    lo[1] = Math.min(lo[1], z);
                    hi[0] = Math.max(hi[0], x);
                    hi[1] = Math.max(hi[1], z);
                };
        if (world) {
            int[] regions = regions(input);
            if (regions == null) throw new IOException("No region files in " + input);
            Blocks.scan(
                    input,
                    regions[0] * 512,
                    y,
                    regions[1] * 512,
                    regions[2] * 512 + 511,
                    y,
                    regions[3] * 512 + 511,
                    extent);
        } else {
            var coverage =
                    Blocks.scan(
                            input,
                            Integer.MIN_VALUE / 2,
                            y,
                            Integer.MIN_VALUE / 2,
                            Integer.MAX_VALUE / 2,
                            y,
                            Integer.MAX_VALUE / 2,
                            extent);
            int[] size = coverage.size();
            if (size != null) return new Box(0, 0, size[0] - 1, size[2] - 1);
        }
        if (lo[0] > hi[0])
            throw new IOException(
                    "No blocks at Y=" + y + "; pass --from X,Z --to X,Z to plot an area anyway");
        int pad = world ? 2 : 1;
        return new Box(lo[0] - pad, lo[1] - pad, hi[0] + pad, hi[1] + pad);
    }

    /** Region coordinate range as minX, minZ, maxX, maxZ, or null. */
    private static int[] regions(Path input) throws IOException {
        List<Path> files = new ArrayList<>();
        if (Files.isRegularFile(input)) files.add(input);
        else
            try (var list = Files.list(Blocks.regionDirectory(input))) {
                list.forEach(files::add);
            }
        int[] r = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (Path file : files) {
            var m =
                    java.util.regex.Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca")
                            .matcher(file.getFileName().toString());
            if (!m.matches()) continue;
            int rx = Integer.parseInt(m.group(1)), rz = Integer.parseInt(m.group(2));
            r[0] = Math.min(r[0], rx);
            r[1] = Math.min(r[1], rz);
            r[2] = Math.max(r[2], rx);
            r[3] = Math.max(r[3], rz);
        }
        return r[0] > r[2] ? null : r;
    }

    /** Fullbright orthographic plan, read from above with a cut at the top layer. */
    private static final class Plan {
        private final Baked baked;
        private final Baked.State[] states;
        private final int[] cells;
        private final boolean[] absent;
        private final Box box;
        private final int y, layers, scale, w, d;
        int cut, below, empty, missing;

        Plan(
                Baked baked,
                Baked.State[] states,
                int[] cells,
                boolean[] absent,
                Box box,
                int y,
                int layers,
                int scale) {
            this.baked = baked;
            this.states = states;
            this.cells = cells;
            this.absent = absent;
            this.box = box;
            this.y = y;
            this.layers = layers;
            this.scale = scale;
            w = box.width();
            d = box.depth();
        }

        BufferedImage draw(int depth) {
            int pw = w * scale, ph = d * scale;
            int[] rgb = new int[pw * ph];
            byte[] layer = new byte[pw * ph]; // -1 absent, -2 nothing within depth
            float[] colour = new float[4];
            for (int cz = 0; cz < d; cz++)
                for (int cx = 0; cx < w; cx++) {
                    int column = cz * w + cx, top = Integer.MAX_VALUE;
                    for (int sz = 0; sz < scale; sz++)
                        for (int sx = 0; sx < scale; sx++) {
                            int px = cx * scale + sx, pz = cz * scale + sz, at = pz * pw + px;
                            if (absent[column]) {
                                rgb[at] =
                                        ((px + pz) / Math.max(2, scale / 4)) % 2 == 0
                                                ? HATCH_A
                                                : HATCH_B;
                                layer[at] = -1;
                                continue;
                            }
                            int hit = trace(cx, cz, (sx + .5f) / scale, (sz + .5f) / scale, colour);
                            layer[at] = (byte) (hit < 0 ? -2 : hit);
                            if (hit >= 0) top = Math.min(top, hit);
                            float f = hit <= 0 ? 1 : Math.max(.35f, .66f - .05f * (hit - 1));
                            rgb[at] =
                                    hit < 0
                                            ? VOID
                                            : rgb(colour[0] * f, colour[1] * f, colour[2] * f);
                        }
                    if (absent[column]) missing++;
                    else if (top == 0) cut++;
                    else if (top != Integer.MAX_VALUE) below++;
                    else empty++;
                }
            // Outline whatever the cut passes through, as on an architectural plan.
            int line = Math.max(1, scale / 10);
            int[] shaded = rgb.clone();
            for (int pz = 0; pz < ph; pz++)
                for (int px = 0; px < pw; px++) {
                    int at = pz * pw + px;
                    if (layer[at] != 0) continue;
                    boolean edge = false;
                    for (int k = 1; k <= line && !edge; k++)
                        edge =
                                px >= k && layer[at - k] != 0
                                        || px + k < pw && layer[at + k] != 0
                                        || pz >= k && layer[at - k * pw] != 0
                                        || pz + k < ph && layer[at + k * pw] != 0;
                    if (edge) shaded[at] = mix(rgb[at], 0x0c0c0c, .85f);
                }
            rgb = shaded;
            if (scale >= 6)
                for (int pz = 0; pz < ph; pz++)
                    for (int px = 0; px < pw; px++) {
                        int wx = box.x0 + px / scale, wz = box.z0 + pz / scale;
                        boolean bx = px % scale == 0, bz = pz % scale == 0;
                        boolean chunk = bx && (wx & 15) == 0 || bz && (wz & 15) == 0;
                        if (chunk) rgb[pz * pw + px] = mix(rgb[pz * pw + px], 0x2060ff, .45f);
                        else if (bx || bz) rgb[pz * pw + px] = mix(rgb[pz * pw + px], 0, .16f);
                    }
            return frame(rgb, pw, ph, depth);
        }

        /**
         * Composites the surfaces a downward ray meets in one column. Returns the first layer hit,
         * or -1.
         */
        private int trace(int cx, int cz, float u, float v, float[] out) {
            float r = 0, g = 0, b = 0, alpha = 0;
            int first = -1;
            for (int l = 0; l < layers && alpha < .99f; l++) {
                int id = cells[(l * d + cz) * w + cx];
                if (id == 0 || states[id] == null) continue;
                int wx = box.x0 + cx, wy = y - l, wz = box.z0 + cz;
                List<float[]> hits = new ArrayList<>(2);
                for (List<Baked.Choice> part : states[id].parts()) {
                    int model = WorldRendererScene.pick(part, wx, wy, wz);
                    for (Baked.Quad q : baked.models().get(model)) hit(q, u, v, hits);
                }
                if (hits.isEmpty()) continue;
                hits.sort((p, q) -> Float.compare(q[0], p[0]));
                for (float[] h : hits) {
                    float a = h[4] * (1 - alpha);
                    r += h[1] * a;
                    g += h[2] * a;
                    b += h[3] * a;
                    alpha += a;
                    if (first < 0) first = l;
                    if (alpha >= .99f) break;
                }
            }
            if (first < 0) return -1;
            // Let the void show through what remains transparent.
            float rest = 1 - alpha;
            out[0] = r + rest * (VOID >> 16 & 255) / 255f;
            out[1] = g + rest * (VOID >> 8 & 255) / 255f;
            out[2] = b + rest * (VOID & 255) / 255f;
            return first;
        }

        /** A downward ray at (u, v) in the block meets this quad: height, colour and alpha. */
        private void hit(Baked.Quad q, float u, float v, List<float[]> hits) {
            Baked.V n = q.n(), p = q.p(), eu = q.eu(), ev = q.ev();
            if (n.y() <= 1e-4f) return;
            float height = p.y() - (n.x() * (u - p.x()) + n.z() * (v - p.z())) / n.y();
            float x = u - p.x(), yy = height - p.y(), z = v - p.z();
            float a = (x * eu.x() + yy * eu.y() + z * eu.z()) / eu.dot(eu);
            if (!(a >= 0 && a <= 1)) return;
            float c = (x * ev.x() + yy * ev.y() + z * ev.z()) / ev.dot(ev);
            if (!(c >= 0 && c <= 1)) return;
            Baked.Texture t = baked.textures().get(q.tex());
            float tu = q.u() + a * q.uu() + c * q.vu(), tv = q.v() + a * q.uv() + c * q.vv();
            int texel =
                    (Math.clamp((int) Math.floor(tv * t.h()), 0, t.h() - 1) * t.w()
                                    + Math.clamp((int) Math.floor(tu * t.w()), 0, t.w() - 1))
                            * 4;
            int alpha = t.rgba()[texel + 3] & 255;
            if (alpha < 26) return;
            float shade = Math.max(q.shade(), .75f);
            hits.add(
                    new float[] {
                        height,
                        (t.rgba()[texel] & 255) / 255f * q.tint().x() * shade,
                        (t.rgba()[texel + 1] & 255) / 255f * q.tint().y() * shade,
                        (t.rgba()[texel + 2] & 255) / 255f * q.tint().z() * shade,
                        t.partial() ? alpha / 255f : 1
                    });
        }

        private BufferedImage frame(int[] plot, int pw, int ph, int depth) {
            Font small = new Font(Font.SANS_SERIF, Font.PLAIN, 11);
            List<Object[]> legend = new ArrayList<>();
            legend.add(new Object[] {null, "cut at Y " + y + " (outlined)"});
            legend.add(new Object[] {new Color(VOID), "nothing within " + depth + " below"});
            legend.add(new Object[] {new Color(HATCH_A), "not stored / outside input"});
            if (scale >= 6) legend.add(new Object[] {new Color(0x2060ff), "chunk border"});
            int width = Math.max(MARGIN_LEFT + pw + MARGIN, 380);
            // Wrap the legend to the plot's width.
            var probe = new BufferedImage(1, 1, BufferedImage.TYPE_INT_RGB).createGraphics();
            FontMetrics measure = probe.getFontMetrics(small);
            probe.dispose();
            int[][] places = new int[legend.size()][];
            for (int i = 0, lx = MARGIN_LEFT, row = 0; i < legend.size(); i++) {
                int itemWidth = 16 + measure.stringWidth((String) legend.get(i)[1]) + 14;
                if (lx > MARGIN_LEFT && lx + itemWidth > width - MARGIN) {
                    lx = MARGIN_LEFT;
                    row++;
                }
                places[i] = new int[] {lx, row};
                lx += itemWidth;
            }
            int rows = places[places.length - 1][1] + 1;
            int height = MARGIN_TOP + ph + MARGIN + rows * 17 + 4;
            var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
            image.setRGB(MARGIN_LEFT, MARGIN_TOP, pw, ph, plot, 0, pw);
            Graphics2D g = image.createGraphics();
            try {
                g.setRenderingHint(
                        RenderingHints.KEY_TEXT_ANTIALIASING,
                        RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
                g.setColor(new Color(0xf4f1ea));
                g.fillRect(0, 0, width, MARGIN_TOP);
                g.fillRect(0, 0, MARGIN_LEFT, height);
                g.fillRect(MARGIN_LEFT + pw, 0, width, height);
                g.fillRect(0, MARGIN_TOP + ph, width, height);
                g.setColor(new Color(0x202020));
                g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 13));
                g.drawString(
                        "Y " + y + "   X " + box.x0 + "…" + box.x1 + "   Z " + box.z0 + "…" + box.z1
                                + "   N ↑",
                        6,
                        16);
                g.setFont(small);
                FontMetrics fm = g.getFontMetrics();
                int step = 1;
                while (step * scale < Math.max(fm.stringWidth("-0000") + 6, 18)) step *= 2;
                for (int x = Math.ceilDiv(box.x0, step) * step; x <= box.x1; x += step) {
                    String s = Integer.toString(x);
                    int cxp = MARGIN_LEFT + (x - box.x0) * scale + scale / 2;
                    g.drawString(s, cxp - fm.stringWidth(s) / 2, MARGIN_TOP - 7);
                    g.drawLine(cxp, MARGIN_TOP - 4, cxp, MARGIN_TOP - 1);
                }
                int zstep = 1;
                while (zstep * scale < fm.getHeight() + 2) zstep *= 2;
                for (int z = Math.ceilDiv(box.z0, zstep) * zstep; z <= box.z1; z += zstep) {
                    String s = Integer.toString(z);
                    int czp = MARGIN_TOP + (z - box.z0) * scale + scale / 2;
                    g.drawString(
                            s, MARGIN_LEFT - 6 - fm.stringWidth(s), czp + fm.getAscent() / 2 - 1);
                    g.drawLine(MARGIN_LEFT - 4, czp, MARGIN_LEFT - 1, czp);
                }
                g.drawString("x →", MARGIN_LEFT + pw - fm.stringWidth("x →"), 30);
                g.drawString("z ↓", 6, 30);
                // Legend
                for (int i = 0; i < legend.size(); i++)
                    swatch(
                            g,
                            places[i][0],
                            MARGIN_TOP + ph + MARGIN + places[i][1] * 17,
                            (Color) legend.get(i)[0],
                            (String) legend.get(i)[1]);
            } finally {
                g.dispose();
            }
            return image;
        }

        private static void swatch(Graphics2D g, int x, int y, Color c, String label) {
            if (c == null) {
                g.setColor(new Color(0x101010));
                g.drawRect(x, y, 11, 11);
                g.drawRect(x + 1, y + 1, 9, 9);
            } else {
                g.setColor(c);
                g.fillRect(x, y, 12, 12);
            }
            g.setColor(new Color(0x202020));
            g.drawString(label, x + 16, y + 10);
        }

        JsonObject layerCounts(List<String> names, int limit) {
            Map<String, Integer> counts = new HashMap<>();
            for (int i = 0; i < w * d; i++)
                if (cells[i] != 0) counts.merge(names.get(cells[i] - 1), 1, Integer::sum);
            JsonObject out = new JsonObject();
            counts.entrySet().stream()
                    .sorted(
                            Map.Entry.<String, Integer>comparingByValue()
                                    .reversed()
                                    .thenComparing(Map.Entry.comparingByKey()))
                    .limit(limit)
                    .forEach(e -> out.addProperty(e.getKey(), e.getValue()));
            return out;
        }
    }

    // ---------------------------------------------------------------- values

    private static int rgb(float r, float g, float b) {
        return Math.round(Math.clamp(r, 0, 1) * 255) << 16
                | Math.round(Math.clamp(g, 0, 1) * 255) << 8
                | Math.round(Math.clamp(b, 0, 1) * 255);
    }

    private static int mix(int a, int b, float t) {
        int r = Math.round((a >> 16 & 255) * (1 - t) + (b >> 16 & 255) * t),
                g = Math.round((a >> 8 & 255) * (1 - t) + (b >> 8 & 255) * t),
                bl = Math.round((a & 255) * (1 - t) + (b & 255) * t);
        return r << 16 | g << 8 | bl;
    }

    private static Path input(String value) throws IOException {
        Path path = Path.of(value).toAbsolutePath().normalize();
        if (!Files.exists(path)) throw new IOException("Missing input: " + path);
        return path;
    }

    private static int integer(String value, String name) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(
                    name + " must be an integer block coordinate: " + value);
        }
    }

    private static int bounded(String value, int fallback, int min, int max, String name) {
        if (value == null) return fallback;
        int n = integer(value, name);
        if (n < min || n > max)
            throw new IllegalArgumentException(name + " must be " + min + ".." + max);
        return n;
    }

    private static int[] pair(String value, String name) {
        String[] parts = value.split(",", -1);
        if (parts.length != 2) throw new IllegalArgumentException(name + " expects X,Z");
        return new int[] {integer(parts[0].trim(), name), integer(parts[1].trim(), name)};
    }
}
