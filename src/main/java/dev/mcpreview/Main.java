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
            mcpreview • offline Minecraft Java 26.4 previews
              world INPUT OUT.png X Y Z YAW PITCH [--feet] [--size 800x500] [--time night|day]
                    [--fov 70] [--brightness 0.5] [--fullbright] [--samples 3] [--distance N]
                    INPUT is a TSV, structure .nbt, Sponge .schem, world or dimension directory, region directory or .mca.
              block STATE OUT.png [--yaw 150] [--pitch 25] [--size 512x512] [--samples 3]
              item ID OUT.png [--view turntable|firstperson|thirdperson|gui|head]
                    [--yaw DEGREES] [--pitch DEGREES] [--cooldown 0..1] [--flag] [--size WxH]
              model ID OUT.png   same views, directly load models/<path>.json
              texture ID_OR_FILE.png OUT.png [--scale 1..128] [--frame N]
              effect ID[,ID...] IMAGE.png OUT.png [--depth METERS] [--switch IMAGE.png --at TICK]
              check --pack DIR_OR_ZIP [--backend vulkan|opengl]

            Add --pack DIR_OR_ZIP to layer a resource pack over vanilla. IDs default to minecraft:.
            Use --effects ID[,ID...] on world or block for depth-aware post effects.
            For effects, use --ticks 10 or e.g. --ticks 0,3,8,15 for a contact sheet,
            --start 100 for the initial game tick and --backend vulkan (default) or opengl.
            Outputs PNGs and a JSON result. Camera coordinates are eye positions unless --feet is set.
            """;
    static final Path CLIENT =
            Path.of(System.getProperty("preview.root", "."))
                    .toAbsolutePath()
                    .normalize()
                    .resolve(".runtime/client.jar");
    private final List<String> positional = new ArrayList<>();
    private final Map<String, String> options = new LinkedHashMap<>();
    private final JsonObject result = new JsonObject();
    private static final Set<String> FLAGS = Set.of("fullbright", "feet", "flag");

    public static void main(String[] args) {
        if (args.length == 0
                || List.of(args).contains("--help")
                || args[0].equals("help")
                || args[0].equals("-h")) {
            System.out.print(HELP);
            return;
        }
        try {
            System.out.println(new Main().run(args));
        } catch (Exception e) {
            if (Boolean.getBoolean("preview.debug")) e.printStackTrace();
            JsonObject error = new JsonObject();
            error.addProperty("error", Objects.toString(e.getMessage(), e.toString()));
            System.err.println(error);
            System.exit(1);
        }
    }

    private JsonObject run(String[] args) throws Exception {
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
                WorldRenderer.render(
                        Baker.bake(assets, states),
                        input,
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

    private WorldView view(boolean block) {
        int[] size = size(block ? "512x512" : "800x500");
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
        boolean save = commandIsRegion();
        return new WorldView(
                x,
                y,
                z,
                yaw,
                pitch,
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
