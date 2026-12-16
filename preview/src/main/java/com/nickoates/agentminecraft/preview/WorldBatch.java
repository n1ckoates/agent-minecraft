package com.nickoates.agentminecraft.preview;

import com.google.gson.*;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.List;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

/**
 * Renders many named views of one block source. Nearby views share one read of the source, every
 * view shares one bake, and views with the same eye and distance share a scene. Each view gets
 * exactly the blocks and lighting a single render would, so a batch image matches the corresponding
 * single command.
 */
final class WorldBatch {
    static final int MAX_VIEWS = 256;
    static final String SHEET = "contact-sheet";

    /**
     * A read may cover a box this many times wider than its widest member before views read
     * separately.
     */
    static final double SHARE = 1.5;

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,63}");
    private static final Set<String> KEYS =
            Set.of(
                    "name",
                    "position",
                    "yaw",
                    "pitch",
                    "feet",
                    "size",
                    "fov",
                    "samples",
                    "time",
                    "brightness",
                    "fullbright",
                    "distance",
                    "effects",
                    "ticks");

    /**
     * A named camera with its settings. {@code effects} is a normalized chain, or null for none.
     */
    record Shot(String name, WorldView view, String effects, List<Integer> ticks) {}

    /** Command-line settings each record starts from. The eye fields of {@code view} are unused. */
    record Defaults(WorldView view, boolean feet, String effects, List<Integer> ticks) {}

    interface Bake {
        Baked bake(List<String> states) throws Exception;
    }

    interface Effect {
        /**
         * Reads {@code folder/input.rgba} and {@code .depth} and writes {@code folder/TICK.png}.
         */
        JsonObject run(Path folder, String chain, int w, int h, List<Integer> ticks)
                throws Exception;
    }

    private WorldBatch() {}

    static String chain(String value) {
        if (value == null || value.isBlank()) return null;
        return String.join(",", Arrays.stream(value.split(",", -1)).map(Assets::id).toList());
    }

    // Parsing

    static List<Shot> parse(String json, Defaults defaults) {
        JsonElement root;
        try {
            root = JsonParser.parseString(json);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("Views file is not valid JSON: " + e.getMessage());
        }
        if (!root.isJsonArray() || root.getAsJsonArray().isEmpty())
            throw new IllegalArgumentException(
                    "Views file must hold a non-empty JSON array of camera records");
        JsonArray array = root.getAsJsonArray();
        if (array.size() > MAX_VIEWS)
            throw new IllegalArgumentException(
                    "Views file holds more than " + MAX_VIEWS + " views");
        List<Shot> shots = new ArrayList<>();
        Set<String> names = new HashSet<>();
        for (int i = 0; i < array.size(); i++) {
            String where = "views[" + i + "]";
            if (!array.get(i).isJsonObject())
                throw new IllegalArgumentException(where + ": expected an object");
            JsonObject o = array.get(i).getAsJsonObject();
            for (String key : o.keySet())
                if (!KEYS.contains(key))
                    throw new IllegalArgumentException(where + ": unknown key \"" + key + "\"");
            String name = text(o, "name", where);
            if (name == null) throw new IllegalArgumentException(where + ": missing name");
            if (!NAME.matcher(name).matches())
                throw new IllegalArgumentException(
                        where
                                + ": name must be 1-64 letters, digits, '.', '_' or '-', starting"
                                + " with a letter or digit");
            // Case-insensitive file systems would let two views overwrite one file.
            if (name.equalsIgnoreCase(SHEET) || !names.add(name.toLowerCase(Locale.ROOT)))
                throw new IllegalArgumentException(where + ": duplicate or reserved name " + name);
            where = where + " (" + name + ")";
            shots.add(shot(o, name, where, defaults));
        }
        return shots;
    }

    private static Shot shot(JsonObject o, String name, String where, Defaults d) {
        WorldView base = d.view();
        JsonElement position = o.get("position");
        if (position == null || !position.isJsonArray() || position.getAsJsonArray().size() != 3)
            throw new IllegalArgumentException(where + ": position must be [x, y, z]");
        double[] eye = new double[3];
        for (int k = 0; k < 3; k++)
            eye[k] = coordinate(position.getAsJsonArray().get(k), where + ": position");
        if (!o.has("yaw") || !o.has("pitch"))
            throw new IllegalArgumentException(where + ": yaw and pitch are required");
        double yaw = coordinate(o.get("yaw"), where + ": yaw");
        double pitch = number(o, "pitch", where, 0, -90, 90);
        boolean feet = bool(o, "feet", where, d.feet());
        int[] size = {base.width(), base.height()};
        if (o.has("size")) size = size(o.get("size"), where);
        String time = text(o, "time", where);
        if (time != null && !time.equals("day") && !time.equals("night"))
            throw new IllegalArgumentException(where + ": time must be day or night");
        WorldView view =
                new WorldView(
                        eye[0],
                        eye[1] + (feet ? 1.62 : 0),
                        eye[2],
                        yaw,
                        pitch,
                        size[0],
                        size[1],
                        number(o, "fov", where, base.fov(), 1, 170),
                        (int) integer(o, "samples", where, base.samples(), 1, 8),
                        time == null ? base.night() : time.equals("night"),
                        number(o, "brightness", where, base.brightness(), 0, 1),
                        bool(o, "fullbright", where, base.fullbright()),
                        number(o, "distance", where, base.distance(), 1, 512));
        String effects = d.effects();
        if (o.has("effects")) effects = effects(o.get("effects"), where);
        List<Integer> ticks = d.ticks();
        if (o.has("ticks")) {
            if (effects == null) throw new IllegalArgumentException(where + ": ticks need effects");
            ticks = ticks(o.get("ticks"), where);
        }
        return new Shot(name, view, effects, ticks);
    }

    private static double coordinate(JsonElement e, String where) {
        if (e == null || !e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber())
            throw new IllegalArgumentException(where + " must be a number");
        double value = e.getAsDouble();
        if (!Double.isFinite(value) || Math.abs(value) > 30000000)
            throw new IllegalArgumentException(where + " is out of range");
        return value;
    }

    private static double number(
            JsonObject o, String key, String where, double fallback, double low, double high) {
        if (!o.has(key)) return fallback;
        double value = coordinate(o.get(key), where + ": " + key);
        if (value < low || value > high)
            throw new IllegalArgumentException(
                    where + ": " + key + " outside " + low + ".." + high);
        return value;
    }

    private static long integer(
            JsonObject o, String key, String where, long fallback, long low, long high) {
        double value = number(o, key, where, fallback, low, high);
        if (value != Math.rint(value))
            throw new IllegalArgumentException(where + ": " + key + " must be a whole number");
        return (long) value;
    }

    private static boolean bool(JsonObject o, String key, String where, boolean fallback) {
        if (!o.has(key)) return fallback;
        JsonElement e = o.get(key);
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isBoolean())
            throw new IllegalArgumentException(where + ": " + key + " must be true or false");
        return e.getAsBoolean();
    }

    private static String text(JsonObject o, String key, String where) {
        if (!o.has(key)) return null;
        JsonElement e = o.get(key);
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isString())
            throw new IllegalArgumentException(where + ": " + key + " must be a string");
        return e.getAsString();
    }

    private static int[] size(JsonElement e, String where) {
        int w, h;
        try {
            if (e.isJsonArray() && e.getAsJsonArray().size() == 2) {
                w = whole(e.getAsJsonArray().get(0));
                h = whole(e.getAsJsonArray().get(1));
            } else if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) {
                String[] parts = e.getAsString().split("x", -1);
                if (parts.length != 2) throw new NumberFormatException();
                w = Integer.parseInt(parts[0]);
                h = Integer.parseInt(parts[1]);
            } else throw new NumberFormatException();
            Pictures.checkSize(w, h);
        } catch (NumberFormatException | IllegalStateException | UnsupportedOperationException x) {
            throw new IllegalArgumentException(
                    where + ": size must be \"WIDTHxHEIGHT\" or [width, height]");
        } catch (IllegalArgumentException x) {
            throw new IllegalArgumentException(where + ": " + x.getMessage());
        }
        return new int[] {w, h};
    }

    private static int whole(JsonElement e) {
        if (!e.isJsonPrimitive() || !e.getAsJsonPrimitive().isNumber())
            throw new NumberFormatException();
        double value = e.getAsDouble();
        if (value != Math.rint(value) || Math.abs(value) > Integer.MAX_VALUE)
            throw new NumberFormatException();
        return (int) value;
    }

    private static String effects(JsonElement e, String where) {
        if (e.isJsonNull()) return null;
        if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) return chain(e.getAsString());
        if (e.isJsonArray()) {
            List<String> ids = new ArrayList<>();
            for (JsonElement id : e.getAsJsonArray()) {
                if (!id.isJsonPrimitive()
                        || !id.getAsJsonPrimitive().isString()
                        || id.getAsString().isBlank())
                    throw new IllegalArgumentException(where + ": effects must be IDs");
                ids.add(id.getAsString());
            }
            return ids.isEmpty() ? null : chain(String.join(",", ids));
        }
        throw new IllegalArgumentException(
                where + ": effects must be a string, an array of IDs or null");
    }

    private static List<Integer> ticks(JsonElement e, String where) {
        String value;
        if (e.isJsonPrimitive()) value = e.getAsString();
        else if (e.isJsonArray()) {
            var parts = new StringJoiner(",");
            for (JsonElement t : e.getAsJsonArray())
                parts.add(t.isJsonPrimitive() ? t.getAsString() : "?");
            value = parts.toString();
        } else value = "?";
        try {
            return Main.ticks(value);
        } catch (IllegalArgumentException x) {
            throw new IllegalArgumentException(
                    where + ": ticks: expected up to 24 increasing ticks in 0..1200");
        }
    }

    // Grouping

    /** Blocks.read keeps blocks within distance + 1 of the eye on every axis. */
    private static double reach(WorldView v) {
        return v.distance() + 1;
    }

    /**
     * Views whose read boxes fit inside one cube at most {@link #SHARE} times the widest member
     * share a read, so a read never grows much beyond what one view needs. Views far apart read
     * separately.
     */
    static List<List<Shot>> group(List<Shot> shots) {
        List<List<Shot>> groups = new ArrayList<>();
        List<double[]> boxes = new ArrayList<>(); // low xyz, high xyz, widest member
        for (Shot shot : shots) {
            WorldView v = shot.view();
            double r = reach(v);
            double[] own = {
                v.x() - r, v.y() - r, v.z() - r, v.x() + r, v.y() + r, v.z() + r, 2 * r
            };
            int chosen = -1;
            for (int g = 0; g < groups.size() && chosen < 0; g++) {
                double[] box = boxes.get(g), merged = merge(box, own);
                if (side(merged) <= SHARE * merged[6] + 1e-9) {
                    boxes.set(g, merged);
                    chosen = g;
                }
            }
            if (chosen < 0) {
                groups.add(new ArrayList<>());
                boxes.add(own);
                chosen = groups.size() - 1;
            }
            groups.get(chosen).add(shot);
        }
        return groups;
    }

    private static double[] merge(double[] a, double[] b) {
        return new double[] {
            Math.min(a[0], b[0]),
            Math.min(a[1], b[1]),
            Math.min(a[2], b[2]),
            Math.max(a[3], b[3]),
            Math.max(a[4], b[4]),
            Math.max(a[5], b[5]),
            Math.max(a[6], b[6])
        };
    }

    private static double side(double[] box) {
        return Math.max(box[3] - box[0], Math.max(box[4] - box[1], box[5] - box[2]));
    }

    /** A camera whose read cube covers every member's read cube. */
    static WorldView reader(List<Shot> group) {
        if (group.size() == 1) return group.getFirst().view();
        double[] box = null;
        for (Shot shot : group) {
            WorldView v = shot.view();
            double r = reach(v);
            double[] own = {
                v.x() - r, v.y() - r, v.z() - r, v.x() + r, v.y() + r, v.z() + r, 2 * r
            };
            box = box == null ? own : merge(box, own);
        }
        WorldView first = group.getFirst().view();
        return new WorldView(
                (box[0] + box[3]) / 2,
                (box[1] + box[4]) / 2,
                (box[2] + box[5]) / 2,
                0,
                0,
                first.width(),
                first.height(),
                first.fov(),
                first.samples(),
                first.night(),
                first.brightness(),
                first.fullbright(),
                side(box) / 2 - 1 + 1e-6);
    }

    // Rendering

    private record Read(List<Shot> shots, Path tsv, List<WorldEntities.Entity> entities) {}

    static JsonObject render(
            Path source,
            List<Shot> shots,
            Path out,
            boolean sheet,
            Path pack,
            Path scratch,
            Assets assets,
            Bake bake,
            Effect effect)
            throws Exception {
        if (Files.exists(out) && !Files.isDirectory(out))
            throw new IOException("--out must be a directory: " + out);
        for (Path input : new Path[] {source, pack})
            if (input != null && Files.isDirectory(input) && out.startsWith(input))
                throw new IOException("Keep --out outside the input and pack: " + out);
        if (Files.isRegularFile(source) && out.equals(source))
            throw new IOException("Input and output must differ");

        Map<Shot, String> errors = new HashMap<>();
        List<Read> reads = new ArrayList<>();
        Set<String> states = new LinkedHashSet<>();
        int index = 0;
        for (List<Shot> group : group(shots)) {
            Deque<List<Shot>> pending = new ArrayDeque<>(List.of(group));
            while (!pending.isEmpty()) {
                List<Shot> members = pending.removeFirst();
                Path tsv = scratch.resolve("read-" + index++ + ".tsv");
                try {
                    WorldView area = reader(members);
                    var entities = WorldEntities.read(source, area);
                    var blocks = Blocks.read(source, tsv, area);
                    if (blocks.isEmpty() && entities.isEmpty())
                        throw new IOException("No blocks or displays near the camera");
                    states.addAll(blocks);
                    states.addAll(WorldEntities.blockStates(entities));
                    reads.add(new Read(members, tsv, entities));
                } catch (IOException e) {
                    Files.deleteIfExists(tsv);
                    if (members.size() > 1) {
                        // A shared read can trip limits that the views alone would not, so retry
                        // them one by one.
                        System.err.println(
                                "preview: batch: reading views separately: " + e.getMessage());
                        for (Shot shot : members) pending.addLast(List.of(shot));
                    } else errors.put(members.getFirst(), e.getMessage());
                }
            }
        }
        System.err.printf(
                "preview: batch: %d views, %d reads, %d block states%n",
                shots.size(), reads.size(), states.size());

        Baked baked = reads.isEmpty() ? null : bake.bake(List.copyOf(states));
        Map<Shot, JsonObject> done = new HashMap<>();
        Files.createDirectories(out);
        int count = 0;
        for (Read read : reads) {
            // Views with the same eye and distance load the same blocks, so they share one scene.
            List<Shot> order = new ArrayList<>(read.shots());
            order.sort(Comparator.comparing(s -> key(s.view())));
            boolean billboards =
                    read.entities().stream()
                            .anyMatch(
                                    e ->
                                            e instanceof WorldEntities.Display d
                                                    && !d.billboard().equals("fixed"));
            String loadedKey = null;
            WorldRendererScene scene = null;
            String sceneError = null;
            for (Shot shot : order) {
                System.err.printf(
                        "preview: batch: view %d/%d %s%n", ++count, shots.size(), shot.name());
                String key =
                        key(shot.view())
                                + (billboards
                                        ? "," + shot.view().yaw() + "," + shot.view().pitch()
                                        : "");
                if (!key.equals(loadedKey)) {
                    loadedKey = key;
                    scene = null;
                    sceneError = null;
                    try {
                        WorldRenderer.check(shot.view());
                        var props =
                                WorldEntityBaker.bake(assets, baked, read.entities(), shot.view());
                        scene =
                                WorldRendererScene.load(
                                        props.baked(), read.tsv(), shot.view(), props.props());
                    } catch (IOException | IllegalArgumentException e) {
                        sceneError = e.getMessage();
                    }
                }
                if (scene == null) {
                    errors.put(shot, sceneError);
                    continue;
                }
                try {
                    done.put(shot, shoot(scene, shot, out, scratch.resolve("view"), effect));
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    if (Boolean.getBoolean("preview.debug")) e.printStackTrace();
                    errors.put(shot, Objects.toString(e.getMessage(), e.toString()));
                }
            }
            Files.deleteIfExists(read.tsv());
        }

        JsonObject result = new JsonObject();
        JsonArray views = new JsonArray();
        List<Path> pictures = new ArrayList<>();
        for (Shot shot : shots) {
            JsonObject entry = done.get(shot);
            if (entry == null) {
                entry = new JsonObject();
                entry.addProperty("name", shot.name());
                entry.addProperty("error", errors.getOrDefault(shot, "not rendered"));
                System.err.println(
                        "preview: batch: "
                                + shot.name()
                                + " failed: "
                                + entry.get("error").getAsString());
                pictures.add(null);
            } else pictures.add(Path.of(entry.get("path").getAsString()));
            views.add(entry);
        }
        result.addProperty("reads", reads.size());
        result.addProperty("states", states.size());
        result.add("views", views);
        if (sheet && pictures.stream().anyMatch(Objects::nonNull)) {
            Path file = out.resolve(SHEET + ".png");
            contactSheet(shots.stream().map(Shot::name).toList(), pictures, file);
            result.addProperty("sheet", file.toString());
        }
        result.addProperty("failed", shots.size() - done.size());
        return result;
    }

    private static String key(WorldView v) {
        return v.x() + "," + v.y() + "," + v.z() + "," + v.distance();
    }

    private static JsonObject shoot(
            WorldRendererScene scene, Shot shot, Path out, Path folder, Effect effect)
            throws Exception {
        WorldView v = shot.view();
        clear(folder);
        Files.createDirectories(folder);
        try {
            Path picture = folder.resolve("render.png");
            WorldRenderer.render(
                    scene, v, picture, shot.effects() == null ? null : folder.resolve("input"));
            JsonObject entry = new JsonObject();
            entry.addProperty("name", shot.name());
            if (shot.effects() != null) {
                JsonObject info =
                        effect.run(folder, shot.effects(), v.width(), v.height(), shot.ticks());
                if (shot.ticks().size() == 1)
                    picture = folder.resolve(shot.ticks().getFirst() + ".png");
                else {
                    picture = folder.resolve("sheet.png");
                    Pictures.sheet(folder, shot.ticks(), v.width(), v.height(), picture);
                }
                entry.add("effects", info.get("effects"));
                entry.add("ticks", new Gson().toJsonTree(shot.ticks()));
            }
            BufferedImage image = Pictures.image(picture);
            Path dest = out.resolve(shot.name() + ".png");
            Files.move(picture, dest, StandardCopyOption.REPLACE_EXISTING);
            entry.addProperty("path", dest.toString());
            entry.addProperty("width", image.getWidth());
            entry.addProperty("height", image.getHeight());
            return entry;
        } finally {
            clear(folder);
        }
    }

    private static void clear(Path folder) throws IOException {
        if (!Files.exists(folder)) return;
        try (var files = Files.walk(folder)) {
            for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(file);
        }
    }

    /**
     * Labelled thumbnails in view order, at most 8192 pixels per side. Failed views show a dark
     * tile.
     */
    static void contactSheet(List<String> names, List<Path> pictures, Path out) throws IOException {
        int n = names.size(), label = 24, gap = 6;
        int columns = Math.max(1, Math.min(n, (int) Math.ceil(Math.sqrt(n)))),
                rows = Math.ceilDiv(n, columns);
        double boxW = Math.min(420, (8192 - gap) / columns - gap),
                boxH = Math.min(300, (8192 - gap) / rows - gap - label);
        List<BufferedImage> images = new ArrayList<>();
        int cellW = 1, cellH = 1;
        for (Path p : pictures) {
            BufferedImage image = p == null ? null : Pictures.image(p);
            images.add(image);
            if (image == null) continue;
            double f = Math.min(1, Math.min(boxW / image.getWidth(), boxH / image.getHeight()));
            cellW = Math.max(cellW, (int) Math.round(image.getWidth() * f));
            cellH = Math.max(cellH, (int) Math.round(image.getHeight() * f));
        }
        int width = gap + columns * (cellW + gap), height = gap + rows * (cellH + label + gap);
        Pictures.checkSize(width, height);
        var sheet = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        try {
            g.setColor(new Color(25, 26, 29));
            g.fillRect(0, 0, width, height);
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setRenderingHint(
                    RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 13));
            FontMetrics metrics = g.getFontMetrics();
            for (int i = 0; i < n; i++) {
                int x = gap + i % columns * (cellW + gap),
                        y = gap + i / columns * (cellH + label + gap);
                BufferedImage image = images.get(i);
                String text = names.get(i);
                if (image == null) {
                    g.setColor(new Color(70, 28, 28));
                    g.fillRect(x, y, cellW, cellH);
                    text += " (failed)";
                } else {
                    double f =
                            Math.min(
                                    (double) cellW / image.getWidth(),
                                    (double) cellH / image.getHeight());
                    f = Math.min(1, f);
                    int w = (int) Math.round(image.getWidth() * f),
                            h = (int) Math.round(image.getHeight() * f);
                    g.drawImage(image, x + (cellW - w) / 2, y + (cellH - h) / 2, w, h, null);
                }
                while (text.length() > 1 && metrics.stringWidth(text) > cellW)
                    text = text.substring(0, text.length() - 1);
                g.setColor(Color.WHITE);
                g.drawString(text, x + 2, y + cellH + label - 7);
            }
        } finally {
            g.dispose();
        }
        if (!ImageIO.write(sheet, "png", out.toFile()))
            throw new IOException("no PNG writer is available");
    }
}
