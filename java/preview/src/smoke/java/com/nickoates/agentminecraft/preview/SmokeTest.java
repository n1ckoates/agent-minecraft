package com.nickoates.agentminecraft.preview;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import java.util.zip.DeflaterOutputStream;
import javax.imageio.ImageIO;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.TagParser;
import net.minecraft.server.packs.PackType;

/**
 * Manual end-to-end check after a Minecraft upgrade. Generates small generic fixtures under
 * build/smoke, drives the CLI that installDist built like a user would, checks basic visual
 * invariants and writes build/smoke/contact-sheet.png for a human to look at.
 *
 * <p>Needs the GPU for post effects (Vulkan and OpenGL). Never starts a Minecraft client or server.
 * Run {@code ./gradlew :preview:smokeTest}, which sets the agentminecraft.cli system property.
 * Exits nonzero if any check failed.
 */
public final class SmokeTest {
    private static final Path ROOT = Path.of("").toAbsolutePath();
    private static final Path OUT = ROOT.resolve("build/smoke");
    private static final Path PACK = OUT.resolve("pack");
    private static final Path CLI =
            Path.of(System.getProperty("agentminecraft.cli", "agent-minecraft"));
    private static final long TIMEOUT_SECONDS = 300;

    private static final int MAGENTA = 0xFF00FF, CYAN = 0x00FFFF, YELLOW = 0xFFFF00;

    private final List<String> failures = new ArrayList<>();
    private final List<Tile> tiles = new ArrayList<>();
    private int passed;
    private Run last;

    record Tile(String label, Path png) {}

    record Run(int exit, String stdout, String stderr, JsonObject json) {
        boolean ok() {
            return exit == 0 && json != null;
        }
    }

    public static void main(String[] args) throws Exception {
        System.setProperty("java.awt.headless", "true");
        if (!CLI.isAbsolute() || !Files.isExecutable(CLI))
            throw new IllegalStateException(
                    "Run ./gradlew :preview:smokeTest to build and locate the CLI: " + CLI);
        SharedConstants.tryDetectVersion();
        var smoke = new SmokeTest();
        smoke.prepare();
        smoke.section("pack checks", smoke::packChecks);
        smoke.section("textures", smoke::textures);
        smoke.section("blocks", smoke::blocks);
        smoke.section("items and models", smoke::items);
        smoke.section("structure NBT", smoke::structure);
        smoke.section("Anvil world", smoke::anvil);
        smoke.section("multiple views", smoke::views);
        smoke.section("post effects", smoke::effects);
        smoke.sheet();
        System.out.println();
        System.out.printf("%d checks passed, %d failed%n", smoke.passed, smoke.failures.size());
        for (String f : smoke.failures) System.out.println("  FAIL " + f);
        System.out.println("Inspect " + OUT.resolve("contact-sheet.png"));
        System.exit(smoke.failures.isEmpty() ? 0 : 1);
    }

    interface Step {
        void run() throws Exception;
    }

    /** One failing section must not hide the rest. */
    private void section(String name, Step step) {
        System.out.println("== " + name);
        try {
            step.run();
        } catch (Exception | AssertionError e) {
            fail(name + ": " + e);
        }
    }

    private void check(String what, boolean ok, Object detail) {
        if (ok) {
            passed++;
            System.out.println("  ok   " + what);
        } else fail(what + " (" + detail + ")");
    }

    private void fail(String message) {
        failures.add(message);
        System.out.println("  FAIL " + message);
    }

    // ------------------------------------------------------------------ running the CLI

    private Run run(String... args) throws Exception {
        var command = new ArrayList<String>();
        command.add(CLI.toString());
        command.add("preview");
        command.addAll(List.of(args));
        System.out.println(
                "  $ agent-minecraft preview " + String.join(" ", args).replace(OUT + "/", ""));
        Path stdout = Files.createTempFile(OUT, "stdout", ".txt"),
                stderr = Files.createTempFile(OUT, "stderr", ".txt");
        try {
            Process process =
                    new ProcessBuilder(command)
                            .directory(OUT.toFile())
                            .redirectOutput(stdout.toFile())
                            .redirectError(stderr.toFile())
                            .start();
            if (!process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new IOException("timed out: " + String.join(" ", args));
            }
            String out = Files.readString(stdout).strip(), err = Files.readString(stderr).strip();
            JsonObject json = null;
            if (!out.isEmpty()) {
                try {
                    JsonElement parsed =
                            JsonParser.parseString(out.lines().reduce((a, b) -> b).orElse(""));
                    if (parsed.isJsonObject()) json = parsed.getAsJsonObject();
                } catch (RuntimeException ignored) {
                    // Reported by the caller as a missing result.
                }
            }
            var result = new Run(process.exitValue(), out, err, json);
            if (result.exit != 0 || !err.isEmpty())
                for (String line : err.lines().limit(8).toList())
                    System.out.println("       " + line);
            return result;
        } finally {
            Files.deleteIfExists(stdout);
            Files.deleteIfExists(stderr);
        }
    }

    /** Runs a render that must succeed, checks the reported path and size, and returns the PNG. */
    private BufferedImage render(String label, Path png, String... args) throws Exception {
        Run r = run(args);
        last = r;
        check(label + " exits 0 with JSON", r.ok(), "exit " + r.exit + ": " + r.stderr);
        if (!r.ok()) return null;
        Path reported = r.json.has("path") ? Path.of(r.json.get("path").getAsString()) : png;
        check(label + " reports its output", reported.equals(png), reported);
        BufferedImage image = ImageIO.read(png.toFile());
        check(label + " writes a PNG", image != null, png);
        if (image == null) return null;
        if (r.json.has("width"))
            check(
                    label + " reports its size",
                    r.json.get("width").getAsInt() == image.getWidth()
                            && r.json.get("height").getAsInt() == image.getHeight(),
                    r.json);
        tiles.add(new Tile(label, png));
        return image;
    }

    private Run mustFail(String label, String expected, String... args) throws Exception {
        Run r = run(args);
        check(label + " exits nonzero", r.exit != 0, "exit " + r.exit + ": " + r.stdout);
        check(label + " names " + expected, r.stderr.contains(expected), r.stderr);
        return r;
    }

    // ------------------------------------------------------------------ fixtures

    private void prepare() throws Exception {
        if (Files.exists(OUT))
            try (Stream<Path> walk = Files.walk(OUT)) {
                for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) Files.delete(p);
            }
        Files.createDirectories(OUT);
        writePack(PACK);
        writeStructure(OUT.resolve("room.nbt"));
        writeWorld(OUT.resolve("world"));
        writeFlatImages();
        System.out.println("Fixtures in " + OUT);
    }

    private static void text(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content.replace('\'', '"'));
    }

    private static void raw(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static void png(Path file, BufferedImage image) throws IOException {
        Files.createDirectories(file.getParent());
        ImageIO.write(image, "png", file.toFile());
    }

    private static BufferedImage solid(int w, int h, int rgb) {
        var image = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) image.setRGB(x, y, 0xFF000000 | rgb);
        return image;
    }

    private static String packMetadata() {
        var format = SharedConstants.getCurrentVersion().packVersion(PackType.CLIENT_RESOURCES);
        String pair = "[" + format.major() + "," + format.minor() + "]";
        return "{'pack':{'description':'agent-minecraft preview smoke test','min_format':%s,'max_format':%s}}"
                .formatted(pair, pair);
    }

    private static final String VERTEX = "minecraft:core/screentriangle";

    private static String blitPass(String from) {
        return "{'vertex_shader':'"
                + VERTEX
                + "','fragment_shader':'minecraft:post/blit',"
                + "'inputs':[{'sampler_name':'In','target':'"
                + from
                + "'}],'output':'minecraft:main',"
                + "'uniforms':{'BlitConfig':[{'name':'ColorModulate','type':'vec4','value':[1.0,1.0,1.0,1.0]}]}}";
    }

    private static String effect(String shader, String extraInputs) {
        return "{'targets':{'smoke:swap':{}},'passes':[{'vertex_shader':'"
                + VERTEX
                + "','fragment_shader':'"
                + shader
                + "','inputs':[{'sampler_name':'In','target':'minecraft:main'}"
                + extraInputs
                + "],'output':'smoke:swap'},"
                + blitPass("smoke:swap")
                + "]}";
    }

    private static final String SHADER_HEAD =
            """
            #version 330
            #extension GL_ARB_separate_shader_objects : require

            uniform sampler2D InSampler;
            %s
            layout(std140) uniform SamplerInfo {
                vec2 OutSize;
                vec2 InSize;
            };

            layout(location = 0) in vec2 texCoord;
            layout(location = 0) out vec4 fragColor;
            """;

    /**
     * A generic pack: a vanilla texture override, one custom item and two post effects. The stone
     * override is flat magenta and the marker is cyan over yellow, so both are easy to find.
     */
    static void writePack(Path pack) throws IOException {
        text(pack.resolve("pack.mcmeta"), packMetadata());
        Path assets = pack.resolve("assets");
        png(assets.resolve("minecraft/textures/block/stone.png"), solid(16, 16, MAGENTA));
        var marker = solid(16, 16, CYAN);
        for (int y = 8; y < 16; y++)
            for (int x = 0; x < 16; x++) marker.setRGB(x, y, 0xFF000000 | YELLOW);
        png(assets.resolve("smoke/textures/item/marker.png"), marker);
        text(
                assets.resolve("smoke/models/item/marker.json"),
                "{'parent':'minecraft:item/generated','textures':{'layer0':'smoke:item/marker'}}");
        text(
                assets.resolve("smoke/items/marker.json"),
                "{'model':{'type':'minecraft:model','model':'smoke:item/marker'}}");

        text(assets.resolve("smoke/post_effect/invert.json"), effect("smoke:post/invert", ""));
        raw(
                assets.resolve("smoke/shaders/post/invert.fsh"),
                SHADER_HEAD.formatted("")
                        + """

                        void main() {
                            vec4 color = texture(InSampler, texCoord);
                            fragColor = vec4(1.0 - color.rgb, 1.0);
                        }
                        """);
        text(
                assets.resolve("smoke/post_effect/depth.json"),
                effect(
                        "smoke:post/depth",
                        ",{'sampler_name':'Depth','target':'minecraft:main','use_depth_buffer':true}"));
        raw(
                assets.resolve("smoke/shaders/post/depth.fsh"),
                SHADER_HEAD.formatted("uniform sampler2D DepthSampler;")
                        + """

                        // Raw depth as grey, so sky and blocks separate whichever way depth runs.
                        void main() {
                            float d = texture(DepthSampler, texCoord).r;
                            fragColor = vec4(vec3(clamp(d * 40.0, 0.0, 1.0)), 1.0);
                        }
                        """);
    }

    /** Copies of the good pack with exactly one defect each. */
    private static Path badPack(String name, String defect) throws IOException {
        Path pack = OUT.resolve("bad/" + name);
        text(pack.resolve("pack.mcmeta"), packMetadata());
        switch (defect) {
            case "model" -> {
                text(
                        pack.resolve("assets/smoke/items/broken.json"),
                        "{'model':{'type':'minecraft:model','model':'smoke:item/broken'}}");
                text(
                        pack.resolve("assets/smoke/models/item/broken.json"),
                        "{'parent':'minecraft:item/generated','textures':{'layer0':'smoke:item/does_not_exist'}}");
            }
            case "shader" -> {
                text(
                        pack.resolve("assets/smoke/post_effect/broken.json"),
                        effect("smoke:post/broken", ""));
                raw(
                        pack.resolve("assets/smoke/shaders/post/broken.fsh"),
                        SHADER_HEAD.formatted("")
                                + "\nvoid main() {\n    fragColor = vec4(undefined_name, 1.0);\n}\n");
            }
            case "format" ->
                    text(
                            pack.resolve("pack.mcmeta"),
                            "{'pack':{'description':'old','min_format':[65,0],'max_format':[65,0]}}");
            default -> throw new IllegalArgumentException(defect);
        }
        return pack;
    }

    /**
     * A 7×5×7 room in a vanilla structure file: magenta-able stone floor, a plank back wall, a
     * lantern, plus a block display, an item display of the custom marker and a painting.
     */
    static void writeStructure(Path file) throws Exception {
        String[] palette = {
            "{Name:'minecraft:stone'}",
            "{Name:'minecraft:oak_planks'}",
            "{Name:'minecraft:lantern',Properties:{hanging:'false',waterlogged:'false'}}",
            "{Name:'minecraft:oak_stairs',Properties:{facing:'south',half:'bottom',shape:'straight',waterlogged:'false'}}",
        };
        var blocks = new StringBuilder();
        for (int x = 0; x < 7; x++)
            for (int z = 0; z < 7; z++) {
                block(blocks, x, 0, z, 0);
                if (z == 6) for (int y = 1; y < 5; y++) block(blocks, x, y, z, 1);
            }
        block(blocks, 1, 1, 4, 2);
        block(blocks, 5, 1, 4, 3);
        String snbt =
                ("{DataVersion:%d,size:[7,5,7],palette:[%s],blocks:[%s],entities:["
                                + "{pos:[1.5d,1d,2.5d],blockPos:[1,1,2],nbt:{id:'minecraft:block_display',"
                                + "  block_state:{Name:'minecraft:gold_block'},"
                                + "  transformation:{translation:[-0.25f,0f,-0.25f],left_rotation:[0f,0f,0f,1f],scale:[0.5f,0.5f,0.5f],right_rotation:[0f,0f,0f,1f]}}},"
                                + "{pos:[4.5d,2d,3.5d],blockPos:[4,2,3],nbt:{id:'minecraft:item_display',item_display:'fixed',"
                                + "  item:{id:'minecraft:paper',count:1,components:{'minecraft:item_model':'smoke:marker'}}}},"
                                + "{pos:[3.5d,2.5d,5.96875d],blockPos:[3,2,5],nbt:{id:'minecraft:painting',variant:'minecraft:kebab',facing:2b}}"
                                + "]}")
                        .formatted(dataVersion(), String.join(",", palette), blocks)
                        .replace('\'', '"');
        NbtIo.writeCompressed(TagParser.parseCompoundFully(snbt), file);
    }

    private static void block(StringBuilder out, int x, int y, int z, int state) {
        if (!out.isEmpty()) out.append(',');
        out.append("{pos:[")
                .append(x)
                .append(',')
                .append(y)
                .append(',')
                .append(z)
                .append("],state:")
                .append(state)
                .append('}');
    }

    private static int dataVersion() {
        return SharedConstants.getCurrentVersion().dataVersion().version();
    }

    /**
     * One full chunk at 0,0: a uniform stone section at Y 3, a paletted section at Y 4 with a stone
     * floor at y = 64, a plank pillar and a sea lantern, plus a block display in the entity region.
     */
    static void writeWorld(Path world) throws Exception {
        Path dimension = world.resolve("dimensions/minecraft/overworld");
        int version = dataVersion();
        String[] palette = {
            "minecraft:air", "minecraft:stone", "minecraft:oak_planks", "minecraft:sea_lantern"
        };
        int[] cells = new int[4096];
        for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) cells[z << 4 | x] = 1;
        for (int y = 1; y < 5; y++) cells[y << 8 | 12 << 4 | 8] = 2;
        cells[1 << 8 | 10 << 4 | 4] = 3;
        long[] data = new long[256]; // 4 bits per entry, 16 per long
        for (int i = 0; i < 4096; i++) data[i / 16] |= (long) cells[i] << (i % 16 * 4);
        byte[] light = new byte[2048];
        for (int i = 0; i < 4096; i++) {
            int x = i & 15, y = i >> 8, z = i >> 4 & 15;
            int level = Math.max(0, 15 - Math.abs(x - 4) - Math.abs(y - 1) - Math.abs(z - 10));
            if (cells[i] == 0 || cells[i] == 3) light[i >> 1] |= (byte) (level << (i % 2 * 4));
        }
        var names = new StringBuilder();
        for (String p : palette)
            names.append(names.isEmpty() ? "" : ",").append("{Name:'").append(p).append("'}");
        String chunk =
                ("{DataVersion:%d,xPos:0,zPos:0,yPos:-4,Status:'minecraft:full',sections:["
                                + "{Y:3b,block_states:{palette:[{Name:'minecraft:stone'}]},biomes:{palette:['minecraft:plains']}},"
                                + "{Y:4b,block_states:{palette:[%s]},biomes:{palette:['minecraft:plains']}}"
                                + "],block_entities:[]}")
                        .formatted(version, names)
                        .replace('\'', '"');
        CompoundTag root = TagParser.parseCompoundFully(chunk);
        var section = root.getListOrEmpty("sections").getCompoundOrEmpty(1);
        section.getCompoundOrEmpty("block_states").putLongArray("data", data);
        section.putByteArray("BlockLight", light);
        region(dimension.resolve("region/r.0.0.mca"), root);

        String entities =
                ("{DataVersion:%d,Position:[I;0,0],Entities:[{id:'minecraft:block_display',"
                                + "Pos:[11.5d,65d,6.5d],Rotation:[45f,0f],block_state:{Name:'minecraft:diamond_block'},"
                                + "transformation:{translation:[-0.5f,0f,-0.5f],left_rotation:[0f,0f,0f,1f],scale:[1f,1f,1f],right_rotation:[0f,0f,0f,1f]}}]}")
                        .formatted(version)
                        .replace('\'', '"');
        region(dimension.resolve("entities/r.0.0.mca"), TagParser.parseCompoundFully(entities));
    }

    /** One zlib chunk at local 0,0 in the first sector after the headers. */
    private static void region(Path file, CompoundTag chunk) throws IOException {
        Files.createDirectories(file.getParent());
        var bytes = new ByteArrayOutputStream();
        try (var out = new DataOutputStream(new DeflaterOutputStream(bytes))) {
            NbtIo.write(chunk, out);
        }
        byte[] data = bytes.toByteArray();
        try (var raf = new RandomAccessFile(file.toFile(), "rw")) {
            int sectors = (data.length + 5 + 4095) / 4096;
            raf.setLength(8192);
            raf.seek(0);
            raf.writeInt(2 << 8 | sectors);
            raf.seek(8192);
            raf.writeInt(data.length + 1);
            raf.writeByte(2);
            raf.write(data);
            raf.setLength(8192 + sectors * 4096L);
        }
    }

    /** Left half red, right half blue; the switch frame is green. */
    private static void writeFlatImages() throws IOException {
        var split = solid(96, 64, 0xD02010);
        for (int y = 0; y < 64; y++) for (int x = 48; x < 96; x++) split.setRGB(x, y, 0xFF1030C0);
        png(OUT.resolve("flat/split.png"), split);
        png(OUT.resolve("flat/green.png"), solid(96, 64, 0x20C040));
    }

    // ------------------------------------------------------------------ image measures

    private static int rgb(BufferedImage image, int x, int y) {
        return image.getRGB(x, y) & 0xFFFFFF;
    }

    private static int alpha(BufferedImage image, int x, int y) {
        return image.getRGB(x, y) >>> 24;
    }

    private static int channel(int rgb, int shift) {
        return rgb >> shift & 255;
    }

    /** Fraction of opaque pixels near a colour, by max channel distance. */
    private static double share(BufferedImage image, int target, int tolerance) {
        long hits = 0, total = 0;
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) {
                if (alpha(image, x, y) < 128) continue;
                total++;
                if (distance(rgb(image, x, y), target) <= tolerance) hits++;
            }
        return total == 0 ? 0 : (double) hits / total;
    }

    private static int distance(int a, int b) {
        int d = 0;
        for (int s = 0; s <= 16; s += 8) d = Math.max(d, Math.abs(channel(a, s) - channel(b, s)));
        return d;
    }

    /** Standard deviation of luma, 0..255. Near zero means a blank or flat frame. */
    private static double spread(BufferedImage image) {
        double sum = 0, squares = 0;
        int n = image.getWidth() * image.getHeight();
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) {
                double l = luma(rgb(image, x, y));
                sum += l;
                squares += l * l;
            }
        double mean = sum / n;
        return Math.sqrt(Math.max(0, squares / n - mean * mean));
    }

    private static double luma(int rgb) {
        return .2126 * channel(rgb, 16) + .7152 * channel(rgb, 8) + .0722 * channel(rgb, 0);
    }

    /** Mean of |a + b - 255| over channels, for a frame and its inverse. */
    private static double inverseError(BufferedImage a, BufferedImage b) {
        double sum = 0;
        for (int y = 0; y < a.getHeight(); y++)
            for (int x = 0; x < a.getWidth(); x++)
                for (int s = 0; s <= 16; s += 8)
                    sum += Math.abs(channel(rgb(a, x, y), s) + channel(rgb(b, x, y), s) - 255);
        return sum / (3.0 * a.getWidth() * a.getHeight());
    }

    private static double meanDifference(BufferedImage a, BufferedImage b) {
        double sum = 0;
        for (int y = 0; y < a.getHeight(); y++)
            for (int x = 0; x < a.getWidth(); x++)
                for (int s = 0; s <= 16; s += 8)
                    sum += Math.abs(channel(rgb(a, x, y), s) - channel(rgb(b, x, y), s));
        return sum / (3.0 * a.getWidth() * a.getHeight());
    }

    private static boolean sameSize(BufferedImage a, BufferedImage b) {
        return a != null
                && b != null
                && a.getWidth() == b.getWidth()
                && a.getHeight() == b.getHeight();
    }

    private static String fmt(double v) {
        return String.format(Locale.ROOT, "%.3f", v);
    }

    // ------------------------------------------------------------------ scenarios

    private void packChecks() throws Exception {
        for (String backend : List.of("vulkan", "opengl")) {
            Run r = run("check", "--pack", PACK.toString(), "--backend", backend);
            check("check " + backend + " passes the generic pack", r.ok(), r.stderr);
            if (!r.ok()) continue;
            JsonObject c = r.json.getAsJsonObject("check");
            String effects = String.valueOf(c.get("effects"));
            check(
                    "check " + backend + " compiles both post effects",
                    effects.contains("smoke:invert") && effects.contains("smoke:depth"),
                    effects);
            check(
                    "check " + backend + " counts the custom item",
                    c.has("items") && c.get("items").getAsInt() >= 1,
                    c);
        }
        mustFail(
                "check of a model with a missing texture",
                "smoke:item/does_not_exist",
                "check",
                "--pack",
                badPack("model", "model").toString());
        mustFail(
                "check of a shader that does not compile",
                "smoke:broken",
                "check",
                "--pack",
                badPack("shader", "shader").toString());
        mustFail(
                "check of an old pack format",
                "pack does not support",
                "check",
                "--pack",
                badPack("format", "format").toString());
        mustFail("check without a pack", "--pack", "check");
    }

    private void textures() throws Exception {
        Path vanilla = OUT.resolve("texture/stone.png"), custom = OUT.resolve("texture/marker.png");
        Files.createDirectories(vanilla.getParent());
        var stone =
                render(
                        "vanilla texture",
                        vanilla,
                        "texture",
                        "block/stone",
                        vanilla.toString(),
                        "--scale",
                        "4");
        if (stone != null) {
            check(
                    "vanilla stone texture is 16×16 scaled 4×",
                    stone.getWidth() == 64 && stone.getHeight() == 64,
                    stone.getWidth());
            int c = rgb(stone, 30, 30);
            check(
                    "vanilla stone is grey",
                    distance(c, channel(c, 8) * 0x010101) < 24 && spread(stone) > 2,
                    Integer.toHexString(c));
        }
        var marker =
                render(
                        "pack texture",
                        custom,
                        "texture",
                        "smoke:item/marker",
                        custom.toString(),
                        "--scale",
                        "4",
                        "--pack",
                        PACK.toString());
        if (marker != null)
            check(
                    "pack texture keeps exact pixels",
                    rgb(marker, 0, 0) == CYAN && rgb(marker, 63, 63) == YELLOW,
                    Integer.toHexString(rgb(marker, 0, 0))
                            + "/"
                            + Integer.toHexString(rgb(marker, 63, 63)));
        mustFail(
                "missing texture",
                "smoke:item/absent",
                "texture",
                "smoke:item/absent",
                OUT.resolve("texture/absent.png").toString(),
                "--pack",
                PACK.toString());
    }

    private void blocks() throws Exception {
        Path dir = Files.createDirectories(OUT.resolve("block"));
        var stairs =
                render(
                        "vanilla stairs",
                        dir.resolve("stairs.png"),
                        "block",
                        "oak_stairs[facing=south]",
                        dir.resolve("stairs.png").toString(),
                        "--size",
                        "256x256");
        if (stairs != null)
            check("stairs frame is not blank", spread(stairs) > 8, fmt(spread(stairs)));
        var plain =
                render(
                        "vanilla stone block",
                        dir.resolve("stone.png"),
                        "block",
                        "stone",
                        dir.resolve("stone.png").toString(),
                        "--size",
                        "256x256");
        var over =
                render(
                        "pack stone block",
                        dir.resolve("stone-pack.png"),
                        "block",
                        "stone",
                        dir.resolve("stone-pack.png").toString(),
                        "--size",
                        "256x256",
                        "--pack",
                        PACK.toString());
        if (plain != null && over != null) {
            // Shading darkens faces, so look for magenta hue rather than the exact colour.
            check(
                    "vanilla stone has no magenta",
                    magentaShare(plain) < .01,
                    fmt(magentaShare(plain)));
            check(
                    "pack override turns stone magenta",
                    magentaShare(over) > .1,
                    fmt(magentaShare(over)));
        }
        var lit =
                render(
                        "lantern block",
                        dir.resolve("lantern.png"),
                        "block",
                        "lantern",
                        dir.resolve("lantern.png").toString(),
                        "--size",
                        "256x256");
        if (lit != null) check("lantern frame is not blank", spread(lit) > 4, fmt(spread(lit)));
    }

    private static double magentaShare(BufferedImage image) {
        long hits = 0;
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) {
                int c = rgb(image, x, y), r = channel(c, 16), g = channel(c, 8), b = channel(c, 0);
                if (r > 60
                        && b > 60
                        && g < Math.min(r, b) / 3
                        && Math.abs(r - b) < Math.max(r, b) / 3) hits++;
            }
        return (double) hits / (image.getWidth() * image.getHeight());
    }

    private void items() throws Exception {
        Path dir = Files.createDirectories(OUT.resolve("item"));
        var apple =
                render(
                        "vanilla apple gui",
                        dir.resolve("apple.png"),
                        "item",
                        "apple",
                        dir.resolve("apple.png").toString(),
                        "--view",
                        "gui",
                        "--size",
                        "128x128");
        if (apple != null) {
            // The GUI view draws an inventory slot behind the item.
            check("apple gui shows red fruit", redDominance(apple) > .15, fmt(redDominance(apple)));
            check(
                    "apple sits in the middle",
                    channel(rgb(apple, 64, 64), 16) > channel(rgb(apple, 64, 64), 8) + 40,
                    Integer.toHexString(rgb(apple, 64, 64)));
        }
        var marker =
                render(
                        "pack marker gui",
                        dir.resolve("marker.png"),
                        "item",
                        "smoke:marker",
                        dir.resolve("marker.png").toString(),
                        "--view",
                        "gui",
                        "--size",
                        "128x128",
                        "--pack",
                        PACK.toString());
        if (marker != null) {
            check("marker shows cyan", share(marker, CYAN, 40) > .2, fmt(share(marker, CYAN, 40)));
            check(
                    "marker shows yellow",
                    share(marker, YELLOW, 40) > .2,
                    fmt(share(marker, YELLOW, 40)));
            // GUI item: texture row 0 (cyan) is on top.
            check("marker is upright", cyanAbove(marker), "yellow above cyan");
        }
        for (String view : List.of("turntable", "firstperson", "thirdperson", "head")) {
            Path png = dir.resolve("marker-" + view + ".png");
            var image =
                    render(
                            "pack marker " + view,
                            png,
                            "item",
                            "smoke:marker",
                            png.toString(),
                            "--view",
                            view,
                            "--pack",
                            PACK.toString());
            if (image != null) {
                // Lighting darkens the faces, so match hue rather than exact colour.
                if (view.equals(
                        "thirdperson")) // The default skin's shirt is cyan too; the item is nearly
                    // edge-on.
                    check(
                            "marker thirdperson shows the yellow half",
                            hue(image, false, 0) > .0005,
                            fmt(hue(image, false, 0)));
                else
                    check(
                            "marker " + view + " shows both halves",
                            hue(image, true, 0) > .002 && hue(image, false, 0) > .002,
                            fmt(hue(image, true, 0)) + "/" + fmt(hue(image, false, 0)));
                if (view.equals("firstperson"))
                    check(
                            "first person holds the marker on the right",
                            hue(image, true, image.getWidth() / 2) > hue(image, true, 0) * .9,
                            "left half");
            }
        }
        var shelf =
                render(
                        "vanilla bookshelf model",
                        dir.resolve("bookshelf-model.png"),
                        "model",
                        "minecraft:block/bookshelf",
                        dir.resolve("bookshelf-model.png").toString(),
                        "--yaw",
                        "220");
        if (shelf != null)
            check("bookshelf model is not blank", spread(shelf) > 8, fmt(spread(shelf)));
        mustFail(
                "unknown item",
                "smoke:nothing",
                "item",
                "smoke:nothing",
                dir.resolve("nothing.png").toString(),
                "--pack",
                PACK.toString());
    }

    /**
     * Share of opaque pixels from {@code fromX} rightwards with the marker's cyan or yellow hue.
     */
    private static double hue(BufferedImage image, boolean cyan, int fromX) {
        long hits = 0, total = 0;
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) {
                if (alpha(image, x, y) < 128) continue;
                total++;
                if (x < fromX) continue;
                int c = rgb(image, x, y), r = channel(c, 16), g = channel(c, 8), b = channel(c, 0);
                boolean match =
                        cyan
                                ? g > 50
                                        && b > 50
                                        && r < Math.min(g, b) / 3
                                        && Math.abs(g - b) < Math.max(g, b) / 4
                                : r > 50
                                        && g > 50
                                        && b < Math.min(r, g) / 3
                                        && Math.abs(r - g) < Math.max(r, g) / 4;
                if (match) hits++;
            }
        return total == 0 ? 0 : (double) hits / total;
    }

    private static double redDominance(BufferedImage image) {
        long red = 0, opaque = 0;
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) {
                if (alpha(image, x, y) < 128) continue;
                opaque++;
                int c = rgb(image, x, y);
                if (channel(c, 16) > channel(c, 8) + 30 && channel(c, 16) > channel(c, 0) + 30)
                    red++;
            }
        return opaque == 0 ? 0 : (double) red / opaque;
    }

    private static boolean cyanAbove(BufferedImage image) {
        double cyanY = 0, yellowY = 0;
        long cyan = 0, yellow = 0;
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) {
                if (alpha(image, x, y) < 128) continue;
                int c = rgb(image, x, y);
                if (distance(c, CYAN) < 40) {
                    cyanY += y;
                    cyan++;
                }
                if (distance(c, YELLOW) < 40) {
                    yellowY += y;
                    yellow++;
                }
            }
        return cyan > 0 && yellow > 0 && cyanY / cyan < yellowY / yellow;
    }

    private void structure() throws Exception {
        Path room = OUT.resolve("room.nbt"),
                dir = Files.createDirectories(OUT.resolve("structure"));
        String[] camera = {"3.5", "3", "-3", "0", "15"};
        Run r =
                run(
                        concat(
                                new String[] {
                                    "world", room.toString(), dir.resolve("room.png").toString()
                                },
                                camera,
                                "--time",
                                "day",
                                "--size",
                                "320x200",
                                "--pack",
                                PACK.toString()));
        check("structure render exits 0", r.ok(), r.stderr);
        if (r.ok()) {
            check("structure reads 4 states", r.json.get("states").getAsInt() == 4, r.json);
            check(
                    "structure bakes the display, item display and painting",
                    r.json.get("props").getAsInt() == 3,
                    r.json);
            var image = ImageIO.read(dir.resolve("room.png").toFile());
            tiles.add(new Tile("structure NBT, pack", dir.resolve("room.png")));
            check(
                    "structure frame is 320×200",
                    image.getWidth() == 320 && image.getHeight() == 200,
                    image.getWidth());
            check("pack floor shows magenta", magentaShare(image) > .05, fmt(magentaShare(image)));
            check(
                    "item display shows the marker",
                    hue(image, true, 0) > .0005 && hue(image, false, 0) > .0005,
                    fmt(hue(image, true, 0)) + "/" + fmt(hue(image, false, 0)));
            // Looking +Z and slightly down: the floor fills the bottom, sky the top.
            check(
                    "camera looks down at the floor, not up",
                    magentaRows(image, true) > magentaRows(image, false),
                    magentaRows(image, true) + " vs " + magentaRows(image, false));
        }
        var night =
                render(
                        "structure at night",
                        dir.resolve("room-night.png"),
                        concat(
                                new String[] {
                                    "world",
                                    room.toString(),
                                    dir.resolve("room-night.png").toString()
                                },
                                camera,
                                "--size",
                                "320x200"));
        var day =
                render(
                        "structure in daylight",
                        dir.resolve("room-day.png"),
                        concat(
                                new String[] {
                                    "world", room.toString(), dir.resolve("room-day.png").toString()
                                },
                                camera,
                                "--size",
                                "320x200",
                                "--time",
                                "day"));
        if (night != null && day != null)
            check(
                    "night is darker than day",
                    meanLuma(night) + 10 < meanLuma(day),
                    fmt(meanLuma(night)) + " vs " + fmt(meanLuma(day)));
        Path tsv = OUT.resolve("lamp.tsv");
        Files.writeString(tsv, "0\t0\t0\tminecraft:stone\t0\n1\t0\t0\tminecraft:glowstone\t15\n");
        var lamp =
                render(
                        "TSV listing",
                        dir.resolve("lamp.png"),
                        "world",
                        tsv.toString(),
                        dir.resolve("lamp.png").toString(),
                        "1",
                        "1.5",
                        "-2.5",
                        "0",
                        "20",
                        "--size",
                        "200x120");
        if (lamp != null) check("TSV frame is not blank", spread(lamp) > 4, fmt(spread(lamp)));
    }

    private static int magentaRows(BufferedImage image, boolean bottom) {
        int rows = 0, h = image.getHeight();
        for (int y = bottom ? h / 2 : 0; y < (bottom ? h : h / 2); y++)
            for (int x = 0; x < image.getWidth(); x++) {
                int c = rgb(image, x, y);
                if (channel(c, 16) > 60
                        && channel(c, 0) > 60
                        && channel(c, 8) < Math.min(channel(c, 16), channel(c, 0)) / 3) {
                    rows++;
                    break;
                }
            }
        return rows;
    }

    private static double meanLuma(BufferedImage image) {
        double sum = 0;
        for (int y = 0; y < image.getHeight(); y++)
            for (int x = 0; x < image.getWidth(); x++) sum += luma(rgb(image, x, y));
        return sum / (image.getWidth() * image.getHeight());
    }

    private static String[] concat(String[] head, String[] middle, String... tail) {
        String[] all = Arrays.copyOf(head, head.length + middle.length + tail.length);
        System.arraycopy(middle, 0, all, head.length, middle.length);
        System.arraycopy(tail, 0, all, head.length + middle.length, tail.length);
        return all;
    }

    private void anvil() throws Exception {
        Path world = OUT.resolve("world"), dir = Files.createDirectories(OUT.resolve("anvil"));
        Path regionFile = world.resolve("dimensions/minecraft/overworld/region/r.0.0.mca");
        byte[] before = Files.readAllBytes(regionFile);
        Run inspect = run("inspect", world.toString(), "8", "64", "8");
        check("inspect exits 0", inspect.ok(), inspect.stderr);
        if (inspect.ok())
            check(
                    "inspect finds the stone floor",
                    "block".equals(str(inspect.json, "status"))
                            && String.valueOf(inspect.json.get("state"))
                                    .contains("minecraft:stone"),
                    inspect.json);
        Run lamp = run("inspect", world.toString(), "4", "65", "10");
        if (lamp.ok())
            check(
                    "inspect finds the sea lantern",
                    String.valueOf(lamp.json.get("state")).contains("sea_lantern"),
                    lamp.json);
        Run absent = run("inspect", world.toString(), "100", "64", "100");
        if (absent.ok())
            check(
                    "inspect reports an unsaved chunk as absent",
                    "absent".equals(str(absent.json, "status")),
                    absent.json);
        Run below = run("inspect", world.toString(), "3", "50", "3");
        if (below.ok())
            check(
                    "inspect reads a uniform section",
                    String.valueOf(below.json.get("state")).contains("minecraft:stone"),
                    below.json);

        var plan =
                render(
                        "Anvil slice",
                        dir.resolve("plan.png"),
                        "slice",
                        world.toString(),
                        "--y",
                        "65",
                        "--from",
                        "0,0",
                        "--to",
                        "15,15",
                        "--scale",
                        "8",
                        "--out",
                        dir.resolve("plan.png").toString());
        if (plan != null) {
            check(
                    "slice is at least 16 blocks at 8 px",
                    plan.getWidth() >= 128 && plan.getHeight() >= 128,
                    plan.getWidth());
            check(
                    "slice lists the planks and sea lantern",
                    String.valueOf(last.json).contains("oak_planks")
                            && String.valueOf(last.json).contains("sea_lantern"),
                    last.json);
        }

        Run r =
                run(
                        "world",
                        world.toString(),
                        dir.resolve("chunk.png").toString(),
                        "8",
                        "68",
                        "-3",
                        "0",
                        "20",
                        "--time",
                        "day",
                        "--size",
                        "320x200");
        check("Anvil render exits 0", r.ok(), r.stderr);
        if (r.ok()) {
            check(
                    "Anvil render bakes the saved block display",
                    r.json.get("props").getAsInt() == 1,
                    r.json);
            check(
                    "Anvil render sees stone, planks and lantern",
                    r.json.get("states").getAsInt() == 3,
                    r.json);
            var image = ImageIO.read(dir.resolve("chunk.png").toFile());
            tiles.add(new Tile("Anvil world, day", dir.resolve("chunk.png")));
            check("Anvil frame is not blank", spread(image) > 8, fmt(spread(image)));
            check(
                    "diamond display is visible",
                    share(image, 0x60D0D0, 70) > .001,
                    fmt(share(image, 0x60D0D0, 70)));
        }
        var dark =
                render(
                        "Anvil world, night",
                        dir.resolve("chunk-night.png"),
                        "world",
                        world.toString(),
                        dir.resolve("chunk-night.png").toString(),
                        "8",
                        "68",
                        "-3",
                        "0",
                        "20",
                        "--size",
                        "320x200");
        if (dark != null) check("night frame is not blank", spread(dark) > 1, fmt(spread(dark)));
        check(
                "inputs stay read-only",
                Arrays.equals(before, Files.readAllBytes(regionFile)),
                regionFile);
    }

    private static String str(JsonObject json, String key) {
        return json.has(key) && json.get(key).isJsonPrimitive()
                ? json.get(key).getAsString()
                : null;
    }

    private void views() throws Exception {
        Path world = OUT.resolve("world"),
                dir = OUT.resolve("views"),
                spec = OUT.resolve("views.json");
        text(
                spec,
                """
                [
                  {'name':'plain','position':[8,68,-3],'yaw':0,'pitch':20},
                  {'name':'inverted','position':[8,68,-3],'yaw':0,'pitch':20,'effects':'smoke:invert'},
                  {'name':'depth','position':[8,68,-3],'yaw':0,'pitch':20,'effects':'smoke:depth'},
                  {'name':'above','position':[8,80,8],'yaw':0,'pitch':89,'fullbright':true,'time':'night'},
                  {'name':'west','position':[24,67,8],'yaw':90,'pitch':10,'size':'200x200'}
                ]
                """);
        Run r =
                run(
                        "world",
                        world.toString(),
                        "--views",
                        spec.toString(),
                        "--out",
                        dir.toString(),
                        "--contact-sheet",
                        "--time",
                        "day",
                        "--size",
                        "240x160",
                        "--pack",
                        PACK.toString());
        check("batch exits 0", r.ok(), r.stderr);
        if (r.json == null) return;
        check(
                "batch reports no failed views",
                r.json.has("failed") && r.json.get("failed").getAsInt() == 0,
                r.json.get("failed"));
        check(
                "batch reports five views",
                r.json.has("views") && r.json.getAsJsonArray("views").size() == 5,
                r.json.get("views"));
        var images = new java.util.HashMap<String, BufferedImage>();
        for (String name : List.of("plain", "inverted", "depth", "above", "west")) {
            BufferedImage image =
                    Files.isRegularFile(dir.resolve(name + ".png"))
                            ? ImageIO.read(dir.resolve(name + ".png").toFile())
                            : null;
            check("view " + name + " written", image != null, name);
            if (image != null) images.put(name, image);
        }
        if (images.containsKey("west"))
            check(
                    "per-view size applies",
                    images.get("west").getWidth() == 200 && images.get("west").getHeight() == 200,
                    images.get("west").getWidth());
        var plain = images.get("plain");
        var inverted = images.get("inverted");
        if (sameSize(plain, inverted))
            check(
                    "Vulkan invert in a batch is the inverse of the CPU frame",
                    inverseError(plain, inverted) < 3,
                    fmt(inverseError(plain, inverted)));
        if (images.containsKey("depth"))
            check(
                    "Vulkan depth separates blocks from sky",
                    spread(images.get("depth")) > 10,
                    fmt(spread(images.get("depth"))));
        if (images.containsKey("above")) {
            check(
                    "top-down view sees the pack floor",
                    magentaShare(images.get("above")) > .1,
                    fmt(magentaShare(images.get("above"))));
        }
        if (images.containsKey("west") && plain != null)
            check(
                    "a different camera gives a different picture",
                    !sameSize(plain, images.get("west"))
                            || meanDifference(plain, images.get("west")) > 5,
                    "same");
        Path sheet = dir.resolve("contact-sheet.png");
        check("batch writes its contact sheet", Files.isRegularFile(sheet), sheet);
        if (Files.isRegularFile(sheet)) tiles.add(new Tile("batch contact sheet", sheet));
        for (String name : List.of("plain", "inverted", "depth", "above", "west"))
            if (images.containsKey(name))
                tiles.add(new Tile("view " + name, dir.resolve(name + ".png")));

        text(
                OUT.resolve("bad-views.json"),
                "[{'name':'contact-sheet','position':[0,0,0],'yaw':0,'pitch':0}]");
        mustFail(
                "reserved view name",
                "contact-sheet",
                "world",
                world.toString(),
                "--views",
                OUT.resolve("bad-views.json").toString(),
                "--out",
                OUT.resolve("bad-views").toString());
    }

    private void effects() throws Exception {
        Path dir = Files.createDirectories(OUT.resolve("effect")),
                split = OUT.resolve("flat/split.png");
        BufferedImage source = ImageIO.read(split.toFile());
        var results = new java.util.HashMap<String, BufferedImage>();
        for (String backend : List.of("vulkan", "opengl")) {
            Path out = dir.resolve("invert-" + backend + ".png");
            var image =
                    render(
                            "invert on " + backend,
                            out,
                            "effect",
                            "smoke:invert",
                            split.toString(),
                            out.toString(),
                            "--pack",
                            PACK.toString(),
                            "--backend",
                            backend);
            if (image == null) continue;
            results.put(backend, image);
            check(
                    "invert on " + backend + " keeps the input size",
                    sameSize(source, image),
                    image.getWidth());
            if (sameSize(source, image)) {
                check(
                        "invert on " + backend + " inverts each pixel",
                        inverseError(source, image) < 2,
                        fmt(inverseError(source, image)));
                check(
                        "invert on " + backend + " keeps left and right in place",
                        distance(rgb(image, 10, 32), 0xFFFFFF - 0xD02010) < 4
                                && distance(rgb(image, 86, 32), 0xFFFFFF - 0x1030C0) < 4,
                        Integer.toHexString(rgb(image, 10, 32))
                                + "/"
                                + Integer.toHexString(rgb(image, 86, 32)));
                check(
                        "invert on " + backend + " is upright",
                        distance(rgb(image, 10, 2), rgb(image, 10, 61)) < 4,
                        "top and bottom differ");
            }
            Path flatDepth = dir.resolve("depth-flat-" + backend + ".png");
            var flat =
                    render(
                            "flat depth on " + backend,
                            flatDepth,
                            "effect",
                            "smoke:depth",
                            split.toString(),
                            flatDepth.toString(),
                            "--pack",
                            PACK.toString(),
                            "--backend",
                            backend,
                            "--depth",
                            "4");
            if (flat != null)
                check(
                        "flat input has uniform depth on " + backend,
                        spread(flat) < 1,
                        fmt(spread(flat)));
        }
        if (results.size() == 2)
            check(
                    "Vulkan and OpenGL agree",
                    meanDifference(results.get("vulkan"), results.get("opengl")) < 1.5,
                    fmt(meanDifference(results.get("vulkan"), results.get("opengl"))));

        Path sheet = dir.resolve("invert-ticks.png");
        var ticks =
                render(
                        "tick sheet with a switch",
                        sheet,
                        "effect",
                        "smoke:invert",
                        split.toString(),
                        sheet.toString(),
                        "--pack",
                        PACK.toString(),
                        "--ticks",
                        "0,2,6",
                        "--switch",
                        OUT.resolve("flat/green.png").toString(),
                        "--at",
                        "4");
        if (ticks != null)
            check(
                    "tick sheet is larger than one frame",
                    ticks.getWidth() > source.getWidth() || ticks.getHeight() > source.getHeight(),
                    ticks.getWidth() + "x" + ticks.getHeight());

        Path depthWorld = dir.resolve("depth-world-opengl.png");
        var world =
                render(
                        "world depth on OpenGL",
                        depthWorld,
                        "world",
                        OUT.resolve("room.nbt").toString(),
                        depthWorld.toString(),
                        "3.5",
                        "3",
                        "-3",
                        "0",
                        "15",
                        "--size",
                        "240x150",
                        "--time",
                        "day",
                        "--pack",
                        PACK.toString(),
                        "--effects",
                        "smoke:depth",
                        "--backend",
                        "opengl");
        if (world != null)
            check("OpenGL depth separates blocks from sky", spread(world) > 10, fmt(spread(world)));
        Path chain = dir.resolve("block-chain-vulkan.png");
        var both =
                render(
                        "block with two chained effects",
                        chain,
                        "block",
                        "stone",
                        chain.toString(),
                        "--size",
                        "160x160",
                        "--pack",
                        PACK.toString(),
                        "--effects",
                        "smoke:invert,smoke:invert");
        if (both != null)
            check(
                    "inverting twice keeps the pack stone magenta",
                    magentaShare(both) > .1,
                    fmt(magentaShare(both)));
        mustFail(
                "unknown effect",
                "smoke:missing",
                "effect",
                "smoke:missing",
                split.toString(),
                dir.resolve("missing.png").toString(),
                "--pack",
                PACK.toString());
    }

    // ------------------------------------------------------------------ contact sheet

    private void sheet() throws IOException {
        int tile = 220, label = 18, columns = 6, pad = 8;
        int rows = Math.max(1, (tiles.size() + columns - 1) / columns);
        int w = columns * (tile + pad) + pad, h = rows * (tile + label + pad) + pad + 28;
        var sheet = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        g.setRenderingHint(
                RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setColor(new Color(0x202226));
        g.fillRect(0, 0, w, h);
        g.setFont(new Font(Font.SANS_SERIF, Font.BOLD, 14));
        g.setColor(failures.isEmpty() ? new Color(0x7CD67C) : new Color(0xFF7070));
        g.drawString(
                "agent-minecraft preview smoke: "
                        + passed
                        + " passed, "
                        + failures.size()
                        + " failed",
                pad,
                20);
        g.setFont(new Font(Font.SANS_SERIF, Font.PLAIN, 11));
        for (int i = 0; i < tiles.size(); i++) {
            Tile t = tiles.get(i);
            int x = pad + i % columns * (tile + pad),
                    y = 28 + pad + i / columns * (tile + label + pad);
            // A checkerboard shows transparency.
            for (int cy = 0; cy < tile; cy += 8)
                for (int cx = 0; cx < tile; cx += 8) {
                    g.setColor(
                            ((cx + cy) / 8 & 1) == 0 ? new Color(0x3A3C40) : new Color(0x2C2E32));
                    g.fillRect(x + cx, y + cy, 8, 8);
                }
            BufferedImage image = Files.isRegularFile(t.png) ? ImageIO.read(t.png.toFile()) : null;
            if (image != null) {
                double s =
                        Math.min(
                                (double) tile / image.getWidth(),
                                (double) tile / image.getHeight());
                int dw = Math.max(1, (int) (image.getWidth() * s)),
                        dh = Math.max(1, (int) (image.getHeight() * s));
                g.setRenderingHint(
                        RenderingHints.KEY_INTERPOLATION,
                        s >= 1
                                ? RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR
                                : RenderingHints.VALUE_INTERPOLATION_BILINEAR);
                g.drawImage(image, x + (tile - dw) / 2, y + (tile - dh) / 2, dw, dh, null);
            }
            g.setColor(new Color(0x55585E));
            g.setStroke(new BasicStroke(1));
            g.drawRect(x, y, tile - 1, tile - 1);
            g.setColor(new Color(0xD8DADF));
            g.drawString(t.label, x + 2, y + tile + 13);
        }
        g.dispose();
        Path file = OUT.resolve("contact-sheet.png");
        ImageIO.write(sheet, "png", file.toFile());
    }
}
