package dev.mcpreview;

import com.google.gson.*;

import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.*;

import javax.imageio.ImageIO;

public final class Main {
    static final String HELP =
            """
            mcpreview • offline Minecraft Java previews
              --version                            report tool, Minecraft and Java versions
              world INPUT OUT.png X Y Z YAW PITCH [--feet] [--size 800x500] [--time night|day]
                    [--fov 70] [--brightness 0.5] [--fullbright] [--samples 3] [--distance N]
                    INPUT is a TSV, structure .nbt, Sponge .schem, world or dimension directory, region directory or .mca.
              world INPUT --views VIEWS.json --out DIR [--contact-sheet] [world options and --effects]
                    VIEWS.json is a JSON array of {"name": "hall", "position": [X, Y, Z], "yaw": 180, "pitch": -6}.
                    A record may also set feet, size ("WxH"), fov, samples, time, brightness, fullbright,
                    distance, effects (null for none) and ticks. Writes DIR/NAME.png per view, plus
                    DIR/contact-sheet.png with --contact-sheet. Reads and bakes the input once for nearby views.
              block STATE OUT.png [--yaw 150] [--pitch 25] [--size 512x512] [--samples 3]
              item ID OUT.png [--view turntable|firstperson|thirdperson|gui|head]
                    [--yaw DEGREES] [--pitch DEGREES] [--cooldown 0..1] [--flag] [--size WxH]
              model ID OUT.png   same views, directly load models/<path>.json
              texture ID_OR_FILE.png OUT.png [--scale 1..128] [--frame N]
              effect ID[,ID...] IMAGE.png OUT.png [--depth METERS] [--switch IMAGE.png --at TICK]
              check --pack DIR_OR_ZIP [--backend vulkan|opengl]
                    Validate models, textures, items, blockstates, sounds, animations and post effects.

            Set MINECRAFT_HOME to override the launcher cache directory (absolute path).
            Add --pack DIR_OR_ZIP to layer a resource pack over vanilla. IDs default to minecraft:.
            Use --effects ID[,ID...] on world or block for depth-aware post effects.
            For effects, use --ticks 10 or e.g. --ticks 0,3,8,15 for a contact sheet,
            --start 100 for the initial game tick and --backend vulkan (default) or opengl.
            Outputs PNGs and a JSON result. Camera coordinates are eye positions unless --feet is set.
            """
                    + Inspection.HELP;
    // Read vanilla resources from the same JAR that supplies the game classes.
    static final Path CLIENT = clientJar();

    private static Path clientJar() {
        var code = net.minecraft.SharedConstants.class.getProtectionDomain().getCodeSource();
        try {
            return Path.of(code.getLocation().toURI());
        } catch (java.net.URISyntaxException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final List<String> positional = new ArrayList<>();
    private final Map<String, String> options = new LinkedHashMap<>();
    private final JsonObject result = new JsonObject();
    private static final Set<String> FLAGS = Set.of("fullbright", "feet", "flag", "contact-sheet");

    public static void main(String[] args) {
        if (args.length == 0
                || List.of(args).contains("--help")
                || args[0].equals("help")
                || args[0].equals("-h")) {
            System.out.print(HELP);
            return;
        }
        try {
            if (args.length == 1 && args[0].equals("--version")) {
                var pins = new Properties();
                try (var stream = Main.class.getResourceAsStream("/minecraft.properties")) {
                    pins.load(stream);
                }
                var version = new JsonObject();
                version.addProperty("tool", "mcpreview");
                version.addProperty("version", Main.class.getPackage().getImplementationVersion());
                version.addProperty("minecraft", pins.getProperty("minecraft.version"));
                version.addProperty("java", Integer.parseInt(pins.getProperty("java.version")));
                System.out.println(version);
                return;
            }
            JsonObject result = new Main().run(args);
            System.out.println(result);
            if (result.has("failed") && result.get("failed").getAsInt() > 0) {
                JsonObject error = new JsonObject();
                error.addProperty("error", result.get("failed").getAsInt() + " views failed");
                System.err.println(error);
                System.exit(1);
            }
        } catch (Exception e) {
            if (Boolean.getBoolean("preview.debug")) e.printStackTrace();
            JsonObject error = new JsonObject();
            error.addProperty("error", Objects.toString(e.getMessage(), e.toString()));
            System.err.println(error);
            System.exit(1);
        }
    }

    private JsonObject run(String[] args) throws Exception {
        if (args[0].equals("inspect") || args[0].equals("slice")) return Inspection.run(args);
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if (!arg.startsWith("--")) {
                positional.add(arg);
                continue;
            }
            String key = arg.substring(2);
            String value = "true";
            if (!FLAGS.contains(key)) {
                if (++i == args.length || args[i].startsWith("--"))
                    throw new IllegalArgumentException("Missing value after " + arg);
                value = args[i];
            }
            if (options.put(key, value) != null)
                throw new IllegalArgumentException("Duplicate " + arg);
        }
        if (positional.isEmpty()) throw new IllegalArgumentException(HELP);
        String command = positional.removeFirst();
        result.addProperty("command", command);
        Path pack = options.containsKey("pack") ? path(options.remove("pack")) : null;
        if (pack != null && !Files.exists(pack)) throw new IOException("Missing pack: " + pack);
        Path scratch = Files.createTempDirectory("mcpreview-");
        try (var assets = new Assets(CLIENT, pack)) {
            if (command.equals("check")) {
                require(0);
                if (pack == null)
                    throw new IllegalArgumentException("check needs --pack DIR_OR_ZIP");
                String backend = backend();
                noExtra();
                result.add(
                        "check",
                        Effects.run(
                                scratch, CLIENT, pack, backend, "check", 0, 0, List.of(), 0, -1));
                return result;
            }
            if (command.equals("world") && options.containsKey("views"))
                return batch(assets, pack, scratch);
            if (!List.of("world", "block", "texture", "model", "item", "effect").contains(command))
                throw new IllegalArgumentException(HELP);
            require(command.equals("world") ? 7 : command.equals("effect") ? 3 : 2);
            String source = positional.getFirst();
            boolean flat = command.equals("effect");
            Path dest = path(positional.get(flat ? 2 : 1));
            if (!dest.toString().endsWith(".png"))
                throw new IOException("Specify a .png output file");
            if ((flat || command.equals("texture") || command.equals("world"))
                            && dest.equals(path(flat ? positional.get(1) : source))
                    || flat
                            && options.containsKey("switch")
                            && dest.equals(path(options.get("switch")))
                    || dest.equals(pack)) throw new IOException("Input and output must differ");
            String chain =
                    flat
                            ? source
                            : command.equals("world") || command.equals("block")
                                    ? options.remove("effects")
                                    : null;
            Path picture = scratch.resolve("preview.png");
            int w, h;
            if (command.equals("world") || command.equals("block")) {
                boolean block = command.equals("block");
                WorldView camera = view(block);
                w = camera.width();
                h = camera.height();
                Path input = scratch.resolve("blocks.tsv");
                List<String> states;
                if (block) {
                    if (source.chars().anyMatch(Character::isWhitespace))
                        throw new IOException("Invalid block state");
                    String state = source.contains(":") ? source : "minecraft:" + source;
                    Files.writeString(input, "0\t0\t0\t" + state + "\t0\n");
                    states = List.of(state);
                } else states = Blocks.read(path(source), input, camera);
                result.addProperty("states", states.size());
                WorldRenderer.check(camera);
                var scene =
                        WorldEntityBaker.load(assets, block ? null : path(source), states, camera);
                result.addProperty("props", scene.props().size());
                WorldRenderer.render(
                        WorldRendererScene.load(scene.baked(), input, camera, scene.props()),
                        camera,
                        picture,
                        chain == null ? null : scratch.resolve("input"));
            } else {
                BufferedImage image;
                if (flat) {
                    image = Pictures.image(path(positional.get(1)));
                    double distance = number("depth", 4, 0.05, 100000);
                    Pictures.scene(image, scratch.resolve("input"), distance);
                    if (options.containsKey("switch")) {
                        BufferedImage changed = Pictures.image(path(options.get("switch")));
                        if (changed.getWidth() != image.getWidth()
                                || changed.getHeight() != image.getHeight())
                            throw new IOException("Both frames must have the same dimensions");
                        Pictures.scene(changed, scratch.resolve("changed"), distance);
                    }
                } else if (command.equals("texture")) {
                    image =
                            Pictures.texture(
                                    assets,
                                    source,
                                    integer("scale", 1, 1, 128),
                                    integer("frame", -1, 0, 8192));
                } else {
                    String view =
                            choice(
                                    "view",
                                    "turntable",
                                    "firstperson",
                                    "thirdperson",
                                    "head",
                                    "gui");
                    int[] size =
                            size(
                                    switch (view) {
                                        case "firstperson" -> "960x540";
                                        case "thirdperson" -> "480x640";
                                        default -> "512x512";
                                    });
                    image =
                            ItemRenderer.render(
                                    assets,
                                    Assets.id(source),
                                    command.equals("model"),
                                    view,
                                    size[0],
                                    size[1],
                                    number("yaw", ItemRenderer.AUTO, -3600, 3600),
                                    number("pitch", ItemRenderer.AUTO, -90, 90),
                                    number("cooldown", 0, 0, 1),
                                    options.remove("flag") != null);
                }
                w = image.getWidth();
                h = image.getHeight();
                if (!flat) ImageIO.write(image, "png", picture.toFile());
            }
            if (chain != null) {
                String ids =
                        String.join(
                                ",", Arrays.stream(chain.split(",", -1)).map(Assets::id).toList());
                int swap = -1;
                if (flat && options.remove("switch") != null) {
                    if (!options.containsKey("at"))
                        throw new IllegalArgumentException("--switch requires --at TICK");
                    swap = integer("at", 0, 0, 1200);
                }
                int start = integer("start", 100, 0, 10000000);
                var ticks = ticks(options.remove("ticks"));
                if (swap > ticks.getLast())
                    throw new IllegalArgumentException(
                            "--at must be within the requested timeline");
                String backend = backend();
                noExtra();
                var info =
                        Effects.run(scratch, CLIENT, pack, backend, ids, w, h, ticks, start, swap);
                result.addProperty("backend", backend);
                result.add("effects", info.get("effects"));
                result.add("ticks", new Gson().toJsonTree(ticks));
                if (ticks.size() == 1) picture = scratch.resolve(ticks.getFirst() + ".png");
                else Pictures.sheet(scratch, ticks, w, h, picture);
            }
            noExtra();
            var image = Pictures.image(picture);
            result.addProperty("width", image.getWidth());
            result.addProperty("height", image.getHeight());
            Files.createDirectories(dest.getParent());
            Files.move(picture, dest, StandardCopyOption.REPLACE_EXISTING);
            result.addProperty("path", dest.toString());
            return result;
        } finally {
            try (var files = Files.walk(scratch)) {
                for (Path file : files.sorted(Comparator.reverseOrder()).toList())
                    Files.deleteIfExists(file);
            }
        }
    }

    static List<Integer> ticks(String value) {
        if (value == null) return List.of(10);
        var times = new ArrayList<Integer>();
        for (String s : value.split(",", -1)) {
            int t = Integer.parseInt(s);
            if (t < 0 || t > 1200 || !times.isEmpty() && t <= times.getLast() || times.size() >= 24)
                throw new IllegalArgumentException("Expected up to 24 increasing ticks in 0..1200");
            times.add(t);
        }
        return times;
    }

    /** Renders every view in a --views file. */
    private JsonObject batch(Assets assets, Path pack, Path scratch) throws Exception {
        require(1);
        Path source = path(positional.getFirst());
        if (!Files.exists(source)) throw new IOException("Missing input: " + source);
        Path views = path(options.remove("views"));
        String out = options.remove("out");
        if (out == null) throw new IllegalArgumentException("world --views needs --out DIR");
        boolean sheet = options.remove("contact-sheet") != null;
        boolean feet = options.remove("feet") != null;
        boolean save = source.toString().endsWith(".mca") || Files.isDirectory(source);
        WorldView settings = settings(false, save);
        String chain = WorldBatch.chain(options.remove("effects"));
        boolean timing =
                options.containsKey("ticks")
                        || options.containsKey("start")
                        || options.containsKey("backend");
        List<Integer> ticks = ticks(options.remove("ticks"));
        int start = integer("start", 100, 0, 10000000);
        String backend = backend();
        noExtra();
        var shots =
                WorldBatch.parse(
                        Files.readString(views),
                        new WorldBatch.Defaults(settings, feet, chain, ticks));
        boolean effects = shots.stream().anyMatch(s -> s.effects() != null);
        if (timing && !effects)
            throw new IllegalArgumentException("--ticks, --start and --backend need effects");
        var report =
                WorldBatch.render(
                        source,
                        shots,
                        path(out),
                        sheet,
                        pack,
                        scratch,
                        assets,
                        states -> Baker.bake(assets, states),
                        (folder, ids, w, h, times) ->
                                Effects.run(
                                        folder, CLIENT, pack, backend, ids, w, h, times, start,
                                        -1));
        if (effects) result.addProperty("backend", backend);
        for (var entry : report.entrySet()) result.add(entry.getKey(), entry.getValue());
        return result;
    }

    private WorldView view(boolean block) {
        double x, y, z, yaw, pitch;
        if (block) {
            yaw = number("yaw", 150, -3600, 3600);
            pitch = number("pitch", 25, -90, 90);
            double reach = 3.3 * Math.cos(Math.toRadians(pitch));
            x = 0.5 + reach * Math.sin(Math.toRadians(yaw));
            z = 0.5 - reach * Math.cos(Math.toRadians(yaw));
            y = 0.5 + 3.3 * Math.sin(Math.toRadians(pitch));
        } else {
            x = coordinate(2);
            y = coordinate(3) + (options.remove("feet") != null ? 1.62 : 0);
            z = coordinate(4);
            yaw = coordinate(5);
            pitch = coordinate(6);
            if (Math.abs(pitch) > 90)
                throw new IllegalArgumentException("Pitch must be between -90 and 90");
        }
        WorldView s = settings(block, commandIsRegion());
        return new WorldView(
                x,
                y,
                z,
                yaw,
                pitch,
                s.width(),
                s.height(),
                s.fov(),
                s.samples(),
                s.night(),
                s.brightness(),
                s.fullbright(),
                s.distance());
    }

    /** Size, lighting, sampling and distance options, with the eye at the origin. */
    private WorldView settings(boolean block, boolean save) {
        int[] size = size(block ? "512x512" : "800x500");
        return new WorldView(
                0,
                0,
                0,
                0,
                0,
                size[0],
                size[1],
                number("fov", block ? 33 : 70, 1, 170),
                integer("samples", 3, 1, 8),
                choice("time", block ? "day" : "night", block ? "night" : "day").equals("night"),
                number("brightness", 0.5, 0, 1),
                options.remove("fullbright") != null,
                number("distance", save ? 48 : 160, 1, 512));
    }

    private boolean commandIsRegion() {
        return positional.size() == 7
                && (positional.getFirst().endsWith(".mca")
                        || Files.isDirectory(path(positional.getFirst())));
    }

    private double coordinate(int i) {
        double value = Double.parseDouble(positional.get(i));
        if (!Double.isFinite(value) || Math.abs(value) > 30000000)
            throw new IllegalArgumentException("Invalid coordinate or angle");
        return value;
    }

    private void require(int count) {
        if (positional.size() != count) throw new IllegalArgumentException(HELP);
    }

    private static Path path(String value) {
        return Path.of(value).toAbsolutePath().normalize();
    }

    private void noExtra() {
        if (!options.isEmpty())
            throw new IllegalArgumentException(
                    "Unexpected option --" + options.keySet().iterator().next());
    }

    private int[] size(String fallback) {
        String value = options.remove("size");
        String[] parts = (value == null ? fallback : value).split("x", -1);
        if (parts.length != 2) throw new IllegalArgumentException("Expected --size WIDTHxHEIGHT");
        int w = Integer.parseInt(parts[0]), h = Integer.parseInt(parts[1]);
        Pictures.checkSize(w, h);
        return new int[] {w, h};
    }

    private String backend() {
        return choice("backend", "vulkan", "opengl");
    }

    private String choice(String key, String fallback, String... values) {
        String value = options.remove(key);
        if (value == null || value.equals(fallback)) return fallback;
        if (!List.of(values).contains(value))
            throw new IllegalArgumentException("Invalid --" + key + ": " + value);
        return value;
    }

    private int integer(String key, int fallback, int low, int high) {
        String raw = options.remove(key);
        if (raw == null) return fallback;
        int value = Integer.parseInt(raw);
        if (value < low || value > high)
            throw new IllegalArgumentException("--" + key + " outside " + low + ".." + high);
        return value;
    }

    private double number(String key, double fallback, double low, double high) {
        String raw = options.remove(key);
        if (raw == null) return fallback;
        double value = Double.parseDouble(raw);
        if (!Double.isFinite(value) || value < low || value > high)
            throw new IllegalArgumentException("--" + key + " outside " + low + ".." + high);
        return value;
    }
}
