package com.nickoates.agentminecraft.preview;

import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Writes the inputs of the Go parity test and the digests the Java renderer produces for them. See
 * parity_test.go for how to run it.
 */
public final class ParityDump {
    static final int OX = 1000, OY = 60, OZ = -2000;
    static final float[] SHADE = {.5f, 1, .8f, .8f, .6f, .6f};

    static Baked.V v(float x, float y, float z) {
        return new Baked.V(x, y, z);
    }

    static Baked.Quad quad(
            Baked.V p,
            Baked.V eu,
            Baked.V ev,
            Baked.V n,
            float u,
            float vv0,
            float uu,
            float uv,
            float vu,
            float vv,
            Baked.V tint,
            float shade,
            int tex,
            int cull,
            int glow,
            int ao,
            int fluid,
            int facing) {
        return new Baked.Quad(
                p, eu, ev, n, u, vv0, uu, uv, vu, vv, tint, shade, tex, cull, glow, ao, fluid,
                facing);
    }

    /** A box from lo to hi with the six faces in direction order. */
    static List<Baked.Quad> box(
            float x0,
            float y0,
            float z0,
            float x1,
            float y1,
            float z1,
            int tex,
            boolean cull,
            int glow,
            int ao,
            int fluid,
            Baked.V tint,
            float u,
            float uu,
            float uv,
            float vu,
            float vv) {
        float w = x1 - x0, h = y1 - y0, d = z1 - z0;
        List<Baked.Quad> q = new ArrayList<>();
        Baked.V[] p = {
            v(x0, y0, z0), v(x0, y1, z0), v(x0, y0, z0), v(x0, y0, z1), v(x0, y0, z0), v(x1, y0, z0)
        };
        Baked.V[] eu = {v(w, 0, 0), v(w, 0, 0), v(w, 0, 0), v(w, 0, 0), v(0, 0, d), v(0, 0, d)};
        Baked.V[] ev = {v(0, 0, d), v(0, 0, d), v(0, h, 0), v(0, h, 0), v(0, h, 0), v(0, h, 0)};
        Baked.V[] n = {v(0, -1, 0), v(0, 1, 0), v(0, 0, -1), v(0, 0, 1), v(-1, 0, 0), v(1, 0, 0)};
        for (int f = 0; f < 6; f++)
            q.add(
                    quad(
                            p[f],
                            eu[f],
                            ev[f],
                            n[f],
                            u,
                            0,
                            uu,
                            uv,
                            vu,
                            vv,
                            tint,
                            SHADE[f],
                            tex,
                            cull ? f : -1,
                            glow,
                            ao,
                            fluid,
                            f));
        return q;
    }

    static List<Baked.Quad> cube(int tex, int ao) {
        return box(0, 0, 0, 1, 1, 1, tex, true, 0, ao, 0, v(1, 1, 1), 0, 1, 0, 0, 1);
    }

    static Baked.Texture texture(
            int w, int h, boolean partial, int seed, int alphaEvery, int alpha) {
        byte[] rgba = new byte[w * h * 4];
        for (int i = 0; i < w * h; i++) {
            rgba[i * 4] = (byte) (seed * 37 + i * 29);
            rgba[i * 4 + 1] = (byte) (seed * 71 + i * 13 + 40);
            rgba[i * 4 + 2] = (byte) (seed * 11 + i * 53 + 90);
            rgba[i * 4 + 3] =
                    (byte) (alphaEvery > 0 && i % alphaEvery == 0 ? (i % 2 == 0 ? 0 : 20) : alpha);
        }
        return new Baked.Texture(w, h, partial, rgba);
    }

    static Baked.State state(
            int name,
            int opaque,
            int block,
            int dims,
            int same,
            int emit,
            int fluid,
            int open,
            int full,
            List<List<Baked.Choice>> parts) {
        return new Baked.State(name, opaque, block, dims, same, emit, fluid, open, full, parts);
    }

    static List<List<Baked.Choice>> one(int model) {
        return List.of(List.of(new Baked.Choice(1, model)));
    }

    static Baked baked() {
        List<Baked.Texture> t =
                List.of(
                        texture(4, 4, false, 1, 0, 255), // 0 stone
                        texture(2, 2, false, 2, 0, 255), // 1 lamp
                        texture(2, 2, true, 3, 3, 128), // 2 glass, one clear and one faint texel
                        texture(4, 4, false, 4, 3, 255), // 3 leaves cut out
                        texture(2, 2, true, 5, 0, 160), // 4 water
                        texture(4, 4, false, 6, 0, 255), // 5 grass
                        texture(4, 4, false, 7, 5, 255), // 6 entity
                        texture(2, 2, false, 8, 0, 255), // 7 lava and ore
                        texture(3, 5, true, 9, 4, 200)); // 8 odd-sized partial
        Baked.V white = v(1, 1, 1);
        List<List<Baked.Quad>> m = new ArrayList<>();
        m.add(cube(0, 1)); // 0 stone
        m.add(cube(1, 1)); // 1 lamp
        m.add(cube(2, 1)); // 2 glass
        m.add(
                box(
                        0,
                        0,
                        0,
                        1,
                        1,
                        1,
                        3,
                        false,
                        0,
                        1,
                        0,
                        v(.4f, .8f, .3f),
                        0,
                        1,
                        0,
                        0,
                        1)); // 3 leaves
        List<Baked.Quad> slab =
                new ArrayList<>(box(0, 0, 0, 1, .5f, 1, 0, false, 0, 1, 0, white, 0, 1, 0, 0, .5f));
        m.add(slab); // 4 slab
        m.add(box(0, 0, 0, 1, 1, 1, 5, true, 0, 1, 0, white, .25f, 1, 0, 0, 1)); // 5 grass a
        m.add(box(0, 0, 0, 1, 1, 1, 5, true, 0, 1, 0, white, 0, 0, 1, 1, 0)); // 6 grass b
        m.add(
                box(
                        0,
                        0,
                        0,
                        1,
                        1,
                        1,
                        5,
                        true,
                        0,
                        1,
                        0,
                        v(.6f, .9f, .4f),
                        0,
                        1,
                        0,
                        0,
                        1)); // 7 grass c
        m.add(
                box(
                        0,
                        0,
                        0,
                        1,
                        .875f,
                        1,
                        4,
                        true,
                        0,
                        1,
                        1,
                        v(.25f, .4f, 1),
                        0,
                        1,
                        0,
                        0,
                        1)); // 8 water open
        m.add(
                box(
                        0,
                        0,
                        0,
                        1,
                        1,
                        1,
                        4,
                        true,
                        0,
                        1,
                        1,
                        v(.25f, .4f, 1),
                        0,
                        1,
                        0,
                        0,
                        1)); // 9 water full
        List<Baked.Quad> torch = new ArrayList<>();
        torch.add(
                quad(
                        v(.4f, 0, .5f),
                        v(.2f, 0, 0),
                        v(0, 1.3f, 0),
                        v(0, 0, -1),
                        0,
                        0,
                        1,
                        0,
                        0,
                        1,
                        white,
                        .8f,
                        1,
                        -1,
                        14,
                        0,
                        0,
                        2));
        torch.add(
                quad(
                        v(.5f, 0, .4f),
                        v(0, 0, .2f),
                        v(0, 1.3f, 0),
                        v(1, 0, 0),
                        0,
                        0,
                        1,
                        0,
                        0,
                        1,
                        white,
                        .6f,
                        1,
                        -1,
                        14,
                        0,
                        0,
                        5));
        m.add(torch); // 10 torch reaching up
        List<Baked.Quad> sign = new ArrayList<>();
        sign.add(
                quad(
                        v(-.5f, .2f, .1f),
                        v(2, 0, 0),
                        v(0, .6f, 0),
                        v(0, 0, -1),
                        0,
                        0,
                        1,
                        0,
                        0,
                        1,
                        white,
                        .8f,
                        8,
                        -1,
                        0,
                        1,
                        0,
                        2));
        sign.add(
                quad(
                        v(1.5f, .2f, .1f),
                        v(-2, 0, 0),
                        v(0, .6f, 0),
                        v(0, 0, 1),
                        0,
                        0,
                        1,
                        0,
                        0,
                        1,
                        white,
                        .8f,
                        8,
                        -1,
                        0,
                        1,
                        0,
                        3));
        m.add(sign); // 11 sign across three cells
        m.add(box(0, 0, 0, 1, 1, 1, 7, true, 0, 1, 2, white, 0, 1, 0, 0, 1)); // 12 lava, unlit
        List<Baked.Quad> entity = new ArrayList<>();
        float c = .70710677f;
        entity.add(
                quad(
                        v(.2f, .1f, .5f),
                        v(.4f, 0, -.4f),
                        v(0, 1.4f, 0),
                        v(-c, 0, -c),
                        0,
                        0,
                        1,
                        0,
                        0,
                        1,
                        white,
                        .7f,
                        6,
                        -1,
                        3,
                        -1,
                        0,
                        2));
        entity.add(
                quad(
                        v(.2f, .1f, .5f),
                        v(.4f, 0, .4f),
                        v(0, 1.4f, 0),
                        v(-c, 0, c),
                        0,
                        0,
                        1,
                        0,
                        0,
                        1,
                        white,
                        .7f,
                        6,
                        -1,
                        3,
                        -1,
                        0,
                        4));
        entity.addAll(
                box(
                        .3f,
                        1.5f,
                        .3f,
                        .7f,
                        1.9f,
                        .7f,
                        6,
                        false,
                        3,
                        -1,
                        0,
                        v(1, .8f, .8f),
                        0,
                        1,
                        0,
                        0,
                        1));
        m.add(entity); // 13 entity lit at its cell
        m.add(
                box(
                        -.2f,
                        0,
                        -.2f,
                        1.2f,
                        .8f,
                        1.2f,
                        6,
                        false,
                        9 | 12 << 4,
                        -2,
                        0,
                        white,
                        0,
                        1,
                        0,
                        0,
                        1)); // 14 fixed brightness
        m.add(List.of()); // 15 empty
        m.add(box(0, 0, 0, 1, 1, 1, 7, true, 8, 1, 0, white, 0, 1, 0, 0, 1)); // 16 glowing ore
        m.add(cube(0, 0)); // 17 flat light
        m.add(box(0, 0, 0, 1, 1, 1, 8, true, 0, 1, 0, white, 0, 1, 0, 0, 1)); // 18 odd texture

        Map<String, Baked.State> s = new LinkedHashMap<>();
        s.put("stone", state(0, 1, 63, 0, 0, 0, 0, -1, -1, one(0)));
        s.put("lamp", state(1, 1, 63, 0, 0, 15, 0, -1, -1, one(1)));
        s.put("glass", state(2, 0, 0, 0, 1, 0, 0, -1, -1, one(2)));
        s.put("leaves", state(3, 0, 0, 1, 0, 0, 0, -1, -1, one(3)));
        s.put("slab[type=bottom]", state(4, 0, 1, 0, 0, 0, 0, -1, -1, one(4)));
        s.put(
                "grass",
                state(
                        5,
                        1,
                        63,
                        0,
                        0,
                        0,
                        0,
                        -1,
                        -1,
                        List.of(
                                List.of(
                                        new Baked.Choice(1, 5),
                                        new Baked.Choice(2, 6),
                                        new Baked.Choice(3, 7)))));
        s.put(
                "grass2",
                state(
                        6,
                        1,
                        63,
                        0,
                        0,
                        0,
                        0,
                        -1,
                        -1,
                        List.of(
                                List.of(new Baked.Choice(1, 5), new Baked.Choice(1, 6)),
                                List.of(new Baked.Choice(1, 15)),
                                List.of())));
        s.put("water", state(7, 0, 0, 1, 0, 0, 1, 8, 9, List.of()));
        s.put("lava", state(8, 0, 0, 0, 0, 15, 2, 12, 12, List.of()));
        s.put("torch", state(9, 0, 0, 0, 0, 14, 0, -1, -1, one(10)));
        s.put("sign", state(10, 0, 0, 0, 0, 0, 0, -1, -1, one(11)));
        s.put("ore", state(11, 1, 63, 0, 0, 0, 0, -1, -1, one(16)));
        s.put("flat", state(12, 1, 63, 0, 0, 0, 0, -1, -1, one(17)));
        s.put("odd", state(13, 0, 0, 0, 0, 0, 0, -1, -1, one(18)));
        s.put("glowstone", state(14, 1, 0, 0, 0, 12, 0, -1, -1, one(1)));
        return new Baked(t, m, s);
    }

    static void block(List<String> out, int x, int y, int z, String state, int light) {
        out.add((x + OX) + "\t" + (y + OY) + "\t" + (z + OZ) + "\t" + state + "\t" + light);
    }

    static List<String> blocks() {
        List<String> b = new ArrayList<>();
        for (int x = 0; x < 24; x++)
            for (int z = 0; z < 24; z++) {
                int k = (x * 7 + z * 3) % 11;
                block(b, x, 0, z, k == 0 ? "ore" : k == 1 ? "flat" : "stone", 0);
                boolean pool = x >= 14 && x <= 18 && z >= 14 && z <= 18;
                if (!pool) block(b, x, 1, z, (x + z) % 3 == 0 ? "grass2" : "grass", 0);
            }
        b.add("");
        for (int x = 14; x <= 18; x++)
            for (int z = 14; z <= 18; z++)
                block(b, x, 1, z, x == 18 && z == 18 ? "lava" : "water", 0);
        block(b, 16, 2, 16, "water", 0);
        block(b, 15, 2, 16, "water", 0);
        for (int x = 4; x <= 10; x++)
            for (int z = 4; z <= 10; z++)
                for (int y = 2; y <= 6; y++) {
                    boolean wall = x == 4 || x == 10 || z == 4 || z == 10, roof = y == 6;
                    if (!wall && !roof) continue;
                    String st = "stone";
                    if (wall && !roof && (y == 3 || y == 4) && (x == 7 || z == 7)) st = "glass";
                    if (roof && x > 5 && x < 9 && z > 5 && z < 9)
                        st = (x + z) % 2 == 0 ? "slab[type=bottom]" : "glowstone";
                    if (wall && y == 2 && x == 7 && z == 10) continue; // a doorway
                    if (wall && y == 3 && x == 7 && z == 10) continue;
                    block(b, x, y, z, st, st.equals("glass") ? 12 : st.startsWith("slab") ? 14 : 0);
                }
        block(b, 8, 2, 8, "lamp", 15);
        block(b, 5, 2, 9, "torch", 14);
        block(b, 9, 2, 5, "odd", 9);
        block(b, 7, 2, 6, "sign", 7);
        block(b, 6, 2, 6, "sign", 13);
        for (int y = 2; y <= 6; y++) block(b, 20, y, 4, "stone", 0);
        for (int x = 18; x <= 22; x++)
            for (int z = 2; z <= 6; z++)
                for (int y = 5; y <= 7; y++)
                    if (!(x == 20 && z == 4 && y < 7) && (x + y + z) % 4 != 0)
                        block(b, x, y, z, "leaves", 3);
        block(b, 3, 2, 3, "glass", 0);
        block(b, 3, 3, 3, "glass", 0);
        block(b, 3, 2, 2, "glass", 0);
        block(b, 400, 1, 1, "stone", 0); // beyond --distance
        block(b, -400, 1, 1, "unbaked", 0); // unknown, but beyond --distance
        return b;
    }

    static List<WorldEntityBaker.Prop> props() {
        return List.of(
                new WorldEntityBaker.Prop(13, OX + 6, OY + 2, OZ + 8),
                new WorldEntityBaker.Prop(14, OX + 12, OY + 2, OZ + 12),
                new WorldEntityBaker.Prop(15, OX + 13, OY + 2, OZ + 13),
                new WorldEntityBaker.Prop(13, OX + 26, OY + 2, OZ + 25), // grows the box
                new WorldEntityBaker.Prop(13, OX + 900, OY + 2, OZ + 25)); // beyond --distance
    }

    record Shot(String name, WorldView view) {}

    static List<Shot> shots() {
        return List.of(
                new Shot(
                        "day",
                        new WorldView(
                                OX + 12.3, OY + 10.7, OZ - 6.1, 15, 30, 96, 64, 70, 1, false, .5,
                                false, 48)),
                new Shot(
                        "night",
                        new WorldView(
                                OX + 12.3, OY + 10.7, OZ - 6.1, 15, 30, 64, 48, 70, 2, true, 1,
                                false, 48)),
                new Shot(
                        "inside",
                        new WorldView(
                                OX + 7.5, OY + 3.6, OZ + 7.5, -120, -10, 80, 60, 90, 3, false, 0,
                                false, 40)),
                new Shot(
                        "door",
                        new WorldView(
                                OX + 7.5,
                                OY + 2.62,
                                OZ + 14.25,
                                180,
                                4,
                                72,
                                54,
                                75,
                                2,
                                false,
                                .7,
                                false,
                                40)),
                new Shot(
                        "down",
                        new WorldView(
                                OX + 11.5, OY + 30, OZ + 11.5, 0, 90, 48, 48, 80, 1, false, 1, true,
                                64)),
                new Shot(
                        "above",
                        new WorldView(
                                OX + 12, OY + 40, OZ + 12, 33, 80, 40, 40, 60, 2, true, .25, false,
                                64)),
                new Shot(
                        "level",
                        new WorldView(
                                OX - 3.25, OY + 2.5, OZ + 8.5, -90, 0, 61, 41, 65, 1, false, .5,
                                false, 40)),
                new Shot(
                        "pool",
                        new WorldView(
                                OX + 16.5, OY + 3.8, OZ + 12.2, 10, 35, 50, 50, 70, 2, false, 1,
                                false, 30)));
    }

    static String sha(Path p) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(p)));
    }

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Baked baked = baked();
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(dir.resolve("baked.txt")))) {
            out.println(baked.textures().size());
            for (Baked.Texture t : baked.textures()) {
                StringBuilder line =
                        new StringBuilder(t.w() + " " + t.h() + " " + (t.partial() ? 1 : 0));
                for (byte b : t.rgba()) line.append(' ').append(b & 255);
                out.println(line);
            }
            out.println(baked.models().size());
            for (List<Baked.Quad> model : baked.models()) {
                out.println(model.size());
                for (Baked.Quad q : model) {
                    StringBuilder line = new StringBuilder();
                    for (Baked.V p : new Baked.V[] {q.p(), q.eu(), q.ev(), q.n()})
                        line.append(p.x())
                                .append(' ')
                                .append(p.y())
                                .append(' ')
                                .append(p.z())
                                .append(' ');
                    for (float f : new float[] {q.u(), q.v(), q.uu(), q.uv(), q.vu(), q.vv()})
                        line.append(f).append(' ');
                    line.append(q.tint().x())
                            .append(' ')
                            .append(q.tint().y())
                            .append(' ')
                            .append(q.tint().z())
                            .append(' ')
                            .append(q.shade());
                    for (int i :
                            new int[] {q.tex(), q.cull(), q.glow(), q.ao(), q.fluid(), q.facing()})
                        line.append(' ').append(i);
                    out.println(line);
                }
            }
            out.println(baked.states().size());
            for (var e : baked.states().entrySet()) {
                Baked.State s = e.getValue();
                StringBuilder line = new StringBuilder(e.getKey());
                for (int i :
                        new int[] {
                            s.name(),
                            s.opaque(),
                            s.block(),
                            s.dims(),
                            s.same(),
                            s.emit(),
                            s.fluid(),
                            s.open(),
                            s.full(),
                            s.parts().size()
                        }) line.append(' ').append(i);
                for (List<Baked.Choice> part : s.parts()) {
                    line.append(' ').append(part.size());
                    for (Baked.Choice c : part)
                        line.append(' ').append(c.weight()).append(' ').append(c.model());
                }
                out.println(line);
            }
        }
        try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(dir.resolve("props.txt")))) {
            for (var p : props()) out.println(p.model() + " " + p.x() + " " + p.y() + " " + p.z());
        }
        // Mixed line endings, as readLine accepts them.
        Files.writeString(dir.resolve("blocks.tsv"), String.join("\n", blocks()) + "\n");
        Path scratch = Files.createTempDirectory("parity");
        try (PrintWriter out =
                new PrintWriter(Files.newBufferedWriter(dir.resolve("expected.txt")))) {
            for (Shot shot : shots()) {
                WorldView v = shot.view();
                WorldRendererScene scene =
                        WorldRendererScene.load(baked, dir.resolve("blocks.tsv"), v, props());
                Path base = scratch.resolve(shot.name());
                WorldRenderer.render(scene, v, scratch.resolve(shot.name() + ".png"), base);
                out.println(
                        String.join(
                                " ",
                                shot.name(),
                                Double.toString(v.x()),
                                Double.toString(v.y()),
                                Double.toString(v.z()),
                                Double.toString(v.yaw()),
                                Double.toString(v.pitch()),
                                Integer.toString(v.width()),
                                Integer.toString(v.height()),
                                Double.toString(v.fov()),
                                Integer.toString(v.samples()),
                                Boolean.toString(v.night()),
                                Double.toString(v.brightness()),
                                Boolean.toString(v.fullbright()),
                                Double.toString(v.distance()),
                                sha(Path.of(base + ".rgba")),
                                sha(Path.of(base + ".depth"))));
            }
        }
    }
}

/** Stands in for the entity baker, which needs the game on the class path. */
final class WorldEntityBaker {
    record Prop(int model, int x, int y, int z) {}
}
