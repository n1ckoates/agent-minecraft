package com.nickoates.agentminecraft.preview;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The loaded box of blocks with its light, in coordinates relative to the box corner. Cells outside it are open sky.
 * Storage is split into 16-block sections and untouched ones share arrays, so a sparse or tall box stays cheap.
 */
final class WorldRendererScene {
    static final int QF = 24, QI = 6;
    /** Quad float fields: origin, two edges, normal, squared edge lengths, texture origin and steps, tint, shade. */
    static final int P = 0, EU = 3, EV = 6, N = 9, LU = 12, LV = 13, UV = 14, TINT = 20, SHADE = 23;
    static final int TEX = 0, CULL = 1, GLOW = 2, AO = 3, FLUID = 4, FACING = 5;
    static final int[] STEP_X = {0, 0, 0, 0, -1, 1}, STEP_Y = {-1, 1, 0, 0, 0, 0}, STEP_Z = {0, 0, -1, 1, 0, 0};

    private static final int SECTION = 16 * 16 * 16, MAX_SECTIONS = 1 << 23;
    private static final byte[] DARK = new byte[SECTION], SKY = new byte[SECTION];
    static { Arrays.fill(SKY, (byte) 15); }

    // Baked geometry, flattened so that tracing allocates nothing.
    float[] quadF;
    int[] quadI, modelStart;
    private float[] bounds;  // low then high corner per model
    byte[][] texels;
    int[] texW, texH;
    boolean[] partial;

    private Baked.State[] states;
    int[] stateName, stateFluid;
    boolean[] opaque, same;
    private int[] leaves, enters;  // faces that stop light going out of and into a state

    int ox, oy, oz, nx, ny, nz;
    int sx, sy, sz;
    private char[][] cells;        // state index + 1, or 0
    private byte[][] sky, block;
    int[][] refStart;              // per section, null when nothing is drawn there
    int[] refs;                    // model, x, y, z

    private int blockCount;
    private int[] blocks = new int[5 << 12];  // x, y, z, state, light

    private List<WorldEntityBaker.Prop> props = List.of();

    static WorldRendererScene load(Baked baked, Path tsv, WorldView view) throws IOException {
        return load(baked, tsv, view, List.of());
    }

    /** @param props entity models from {@link WorldEntityBaker}, drawn in place but left out of the light flood */
    static WorldRendererScene load(Baked baked, Path tsv, WorldView view, List<WorldEntityBaker.Prop> props)
            throws IOException {
        WorldRendererScene s = new WorldRendererScene();
        // Like blocks, entities beyond --distance are left out, so a read shared by several views stays per view.
        s.props = props.stream().filter(p -> Math.hypot(p.x() + .5 - view.x(), p.z() + .5 - view.z()) <= view.distance() + 1
                && Math.abs(p.y() + .5 - view.y()) <= view.distance() + 1).toList();
        s.flatten(baked);
        s.read(baked, tsv, view);
        s.placeModels();
        s.light();
        s.blocks = null;
        return s;
    }

    boolean inside(int x, int y, int z) { return x >= 0 && y >= 0 && z >= 0 && x < nx && y < ny && z < nz; }
    int section(int x, int y, int z) { return ((y >> 4) * sz + (z >> 4)) * sx + (x >> 4); }
    static int local(int x, int y, int z) { return (y & 15) << 8 | (z & 15) << 4 | x & 15; }

    /** The state index in a cell of the box, or -1. */
    int cell(int x, int y, int z) {
        char[] c = cells[section(x, y, z)];
        return c == null ? -1 : c[local(x, y, z)] - 1;
    }

    /** Block light in bits 0..3, sky light in bits 4..7, and bit 8 when the cell holds an opaque block. */
    int sample(int x, int y, int z) {
        if (!inside(x, y, z)) return 15 << 4;
        int s = section(x, y, z), i = local(x, y, z);
        char[] c = cells[s];
        int state = c == null ? 0 : c[i];
        return block[s][i] | sky[s][i] << 4 | (state != 0 && opaque[state - 1] ? 256 : 0);
    }

    private void flatten(Baked baked) {
        int count = baked.textures().size();
        texels = new byte[count][]; texW = new int[count]; texH = new int[count]; partial = new boolean[count];
        for (int i = 0; i < count; i++) {
            Baked.Texture t = baked.textures().get(i);
            texels[i] = t.rgba(); texW[i] = t.w(); texH[i] = t.h(); partial[i] = t.partial();
        }
        List<List<Baked.Quad>> models = baked.models();
        modelStart = new int[models.size() + 1];
        for (int m = 0; m < models.size(); m++) modelStart[m + 1] = Math.addExact(modelStart[m], models.get(m).size());
        int quads = modelStart[models.size()];
        quadF = new float[Math.multiplyExact(quads, QF)]; quadI = new int[quads * QI]; bounds = new float[models.size() * 6];
        for (int m = 0, q = 0; m < models.size(); m++) {
            Arrays.fill(bounds, m * 6, m * 6 + 3, 1e9f);
            Arrays.fill(bounds, m * 6 + 3, m * 6 + 6, -1e9f);
            for (Baked.Quad quad : models.get(m)) {
                int f = q * QF, i = q++ * QI;
                put(f + P, quad.p()); put(f + EU, quad.eu()); put(f + EV, quad.ev()); put(f + N, quad.n());
                quadF[f + LU] = quad.eu().dot(quad.eu()); quadF[f + LV] = quad.ev().dot(quad.ev());
                quadF[f + UV] = quad.u(); quadF[f + UV + 1] = quad.v();
                quadF[f + UV + 2] = quad.uu(); quadF[f + UV + 3] = quad.uv();
                quadF[f + UV + 4] = quad.vu(); quadF[f + UV + 5] = quad.vv();
                put(f + TINT, quad.tint()); quadF[f + SHADE] = quad.shade();
                quadI[i + TEX] = quad.tex(); quadI[i + CULL] = quad.cull(); quadI[i + GLOW] = quad.glow();
                quadI[i + AO] = quad.ao(); quadI[i + FLUID] = quad.fluid(); quadI[i + FACING] = quad.facing();
                Baked.V a = quad.p().add(quad.eu()), b = quad.p().add(quad.ev());
                for (Baked.V corner : new Baked.V[] {quad.p(), a, b, a.add(quad.ev())})
                    for (int k = 0; k < 3; k++) {
                        bounds[m * 6 + k] = Math.min(bounds[m * 6 + k], corner.at(k));
                        bounds[m * 6 + 3 + k] = Math.max(bounds[m * 6 + 3 + k], corner.at(k));
                    }
            }
        }
    }

    private void put(int at, Baked.V v) { quadF[at] = v.x(); quadF[at + 1] = v.y(); quadF[at + 2] = v.z(); }

    private void read(Baked baked, Path tsv, WorldView view) throws IOException {
        int count = baked.states().size();
        if (count >= Character.MAX_VALUE) throw new IllegalArgumentException("too many block states: " + count);
        states = new Baked.State[count]; stateName = new int[count]; stateFluid = new int[count];
        opaque = new boolean[count]; same = new boolean[count]; leaves = new int[count]; enters = new int[count];
        Map<String, Integer> ids = HashMap.newHashMap(count);
        for (var entry : baked.states().entrySet()) {
            int i = ids.size();
            Baked.State s = entry.getValue();
            ids.put(entry.getKey(), i);
            states[i] = s; stateName[i] = s.name(); stateFluid[i] = s.fluid();
            opaque[i] = s.opaque() != 0; same[i] = s.same() != 0;
            enters[i] = s.block(); leaves[i] = opaque[i] && s.emit() != 0 ? 0 : s.block();
        }

        int loX = Integer.MAX_VALUE, loY = loX, loZ = loX, hiX = Integer.MIN_VALUE, hiY = hiX, hiZ = hiX;
        long beyond = 0, number = 0;
        try (BufferedReader in = Files.newBufferedReader(tsv)) {
            for (String line; (line = in.readLine()) != null; ) {
                number++;
                if (line.isBlank()) continue;
                int x, y, z, light;
                String name;
                try {
                    int a = line.indexOf('\t'), b = line.indexOf('\t', a + 1), c = line.indexOf('\t', b + 1), d = line.indexOf('\t', c + 1);
                    x = Integer.parseInt(line, 0, a, 10);
                    y = Integer.parseInt(line, a + 1, b, 10);
                    z = Integer.parseInt(line, b + 1, c, 10);
                    name = line.substring(c + 1, d);
                    light = Integer.parseInt(line, d + 1, line.length(), 10);
                    if (name.isEmpty() || light < 0 || light > 15) throw new NumberFormatException();
                } catch (NumberFormatException | IndexOutOfBoundsException e) {
                    throw new IOException(tsv + ":" + number + ": expected x, y, z, block state, light 0..15, separated by tabs");
                }
                double dx = x + .5 - view.x(), dy = y + .5 - view.y(), dz = z + .5 - view.z();
                if (Math.sqrt(dx * dx + dz * dz) > view.distance() || Math.abs(dy) > view.distance()) { beyond++; continue; }
                Integer state = ids.get(name);
                if (state == null) throw new IOException(tsv + ":" + number + ": no baked model for " + name);
                int at = Math.multiplyExact(blockCount++, 5);
                if (at == blocks.length) blocks = Arrays.copyOf(blocks, Math.multiplyExact(blocks.length / 5, 10));
                blocks[at] = x; blocks[at + 1] = y; blocks[at + 2] = z; blocks[at + 3] = state; blocks[at + 4] = light;
                loX = Math.min(loX, x); loY = Math.min(loY, y); loZ = Math.min(loZ, z);
                hiX = Math.max(hiX, x); hiY = Math.max(hiY, y); hiZ = Math.max(hiZ, z);
            }
        }
        if (blockCount == 0 && props.isEmpty())
            throw new IOException("no blocks within --distance of the camera; check the eye coordinates");
        for (WorldEntityBaker.Prop p : props) {  // the box grows to hold every cell an entity model reaches
            int m = p.model();
            if (modelStart[m] == modelStart[m + 1]) continue;
            loX = Math.min(loX, low(p.x(), bounds[m * 6])); hiX = Math.max(hiX, high(p.x(), bounds[m * 6 + 3]));
            loY = Math.min(loY, low(p.y(), bounds[m * 6 + 1])); hiY = Math.max(hiY, high(p.y(), bounds[m * 6 + 4]));
            loZ = Math.min(loZ, low(p.z(), bounds[m * 6 + 2])); hiZ = Math.max(hiZ, high(p.z(), bounds[m * 6 + 5]));
        }
        if (loX > hiX) throw new IOException("nothing to draw within --distance of the camera");
        ox = loX - 3; oy = loY - 3; oz = loZ - 3;
        long wide = (long) hiX - ox + 4, high = (long) hiY - oy + 4, deep = (long) hiZ - oz + 4;
        if (Math.max(wide, Math.max(high, deep)) > 1 << 20 || ((wide + 15) >> 4) * ((high + 15) >> 4) * ((deep + 15) >> 4) > MAX_SECTIONS)
            throw new IllegalArgumentException("the loaded box is too large (" + wide + " x " + high + " x " + deep + "); lower --distance");
        nx = (int) wide; ny = (int) high; nz = (int) deep;
        sx = (nx + 15) >> 4; sy = (ny + 15) >> 4; sz = (nz + 15) >> 4;
        cells = new char[sx * sy * sz][];
        for (int at = 0; at < blockCount * 5; at += 5) {
            int x = blocks[at] -= ox, y = blocks[at + 1] -= oy, z = blocks[at + 2] -= oz, s = section(x, y, z);
            if (cells[s] == null) cells[s] = new char[SECTION];
            cells[s][local(x, y, z)] = (char) (blocks[at + 3] + 1);
        }
        System.err.printf("preview: %d blocks in range, %d beyond --distance, box %d %d %d to %d %d %d%n",
                blockCount, beyond, loX, loY, loZ, hiX, hiY, hiZ);
    }

    /** The client's own position hash, so randomly turned blocks match what a player sees. */
    static int pick(List<Baked.Choice> part, int x, int y, int z) {
        if (part.size() == 1) return part.getFirst().model();
        int total = 0;
        for (Baked.Choice c : part) total += c.weight();
        long l = (long) (x * 3129871) ^ z * 116129781L ^ y;
        l = l * l * 42317861L + l * 11L >> 16;
        long mask = (1L << 48) - 1, seed = (l ^ 0x5DEECE66DL) & mask;
        seed = seed * 0x5DEECE66DL + 11 & mask;
        int bits = (int) (seed >>> 17);
        int n = (total & total - 1) == 0 ? (int) ((long) total * bits >> 31) : bits % total;
        for (Baked.Choice c : part) if ((n -= c.weight()) < 0) return c.model();
        return part.getFirst().model();
    }

    private int[][] refCursor;

    /** Models may poke out of their own cell (banners, signs), so each is listed in every cell it touches. */
    private void placeModels() {
        refStart = new int[cells.length][];
        placeAll(false);
        int total = 0;
        refCursor = new int[cells.length][];
        for (int s = 0; s < refStart.length; s++) {
            int[] start = refStart[s];
            if (start == null) continue;
            for (int i = 0; i <= SECTION; i++) total = start[i] = Math.addExact(total, start[i]);
            refCursor[s] = start.clone();
        }
        refs = new int[Math.multiplyExact(total, 4)];
        placeAll(true);
        refCursor = null;
    }

    private void placeAll(boolean fill) {
        for (int at = 0; at < blockCount * 5; at += 5) {
            int x = blocks[at], y = blocks[at + 1], z = blocks[at + 2];
            Baked.State s = states[blocks[at + 3]];
            for (List<Baked.Choice> part : s.parts())
                if (!part.isEmpty()) place(pick(part, x + ox, y + oy, z + oz), x, y, z, fill);
            if (s.fluid() != 0) {
                int above = cell(x, y + 1, z);
                place(above >= 0 && stateFluid[above] == s.fluid() ? s.full() : s.open(), x, y, z, fill);
            }
        }
        for (WorldEntityBaker.Prop p : props) place(p.model(), p.x() - ox, p.y() - oy, p.z() - oz, fill);
    }

    private void place(int m, int x, int y, int z, boolean fill) {
        if (modelStart[m] == modelStart[m + 1]) return;
        int x0 = low(x, bounds[m * 6]), y0 = low(y, bounds[m * 6 + 1]), z0 = low(z, bounds[m * 6 + 2]);
        int x1 = high(x, bounds[m * 6 + 3]), y1 = high(y, bounds[m * 6 + 4]), z1 = high(z, bounds[m * 6 + 5]);
        for (int cy = y0; cy <= y1; cy++)
            for (int cz = z0; cz <= z1; cz++)
                for (int cx = x0; cx <= x1; cx++) {
                    if (!inside(cx, cy, cz)) continue;
                    int s = section(cx, cy, cz), i = local(cx, cy, cz);
                    if (!fill) {
                        if (refStart[s] == null) refStart[s] = new int[SECTION + 1];
                        refStart[s][i + 1]++;
                        continue;
                    }
                    int to = refCursor[s][i]++ * 4;
                    refs[to] = m; refs[to + 1] = x; refs[to + 2] = y; refs[to + 3] = z;
                }
    }

    private static int low(int cell, float edge) { return (int) Math.floor(cell + edge + 1e-3f); }
    private static int high(int cell, float edge) { return Math.max(cell, (int) Math.ceil(cell + edge - 1e-3f) - 1); }

    /** A step is blocked by an opaque block or by a slab or stair side that fills the shared face. */
    private boolean blocked(int from, int to, int d) {
        return from >= 0 && (leaves[from] >> d & 1) != 0 || to >= 0 && (enters[to] >> (d ^ 1) & 1) != 0;
    }

    private void light() {
        sky = new byte[cells.length][]; block = new byte[cells.length][];
        Arrays.fill(sky, DARK); Arrays.fill(block, DARK);
        for (int z = 0; z < sz; z++) for (int x = 0; x < sx; x++) skyColumn(x, z);
        Queue queue = new Queue();
        seedSky(queue);
        flood(sky, queue);
        for (int at = 0; at < blockCount * 5; at += 5) {
            int emit = states[blocks[at + 3]].emit();
            if (emit == 0) continue;
            set(block, blocks[at], blocks[at + 1], blocks[at + 2], emit);
            queue.add(blocks[at], blocks[at + 1], blocks[at + 2]);
        }
        flood(block, queue);
        // Exported light only adds what the visible blocks don't explain, such as a lamp outside the export. Where
        // some sky already reaches, the gap is our estimate of the sky. On a solid block the number can't say which
        // side was lit, and spreading it would light both sides of a wall.
        Queue skies = new Queue();
        for (int at = 0; at < blockCount * 5; at += 5) {
            int x = blocks[at], y = blocks[at + 1], z = blocks[at + 2], light = blocks[at + 4], s = section(x, y, z), i = local(x, y, z);
            if (opaque[blocks[at + 3]] || light <= Math.max(sky[s][i], block[s][i])) continue;
            boolean open = sky[s][i] > 0;
            set(open ? sky : block, x, y, z, light);
            (open ? skies : queue).add(x, y, z);
        }
        flood(block, queue);
        flood(sky, skies);
    }

    private void set(byte[][] light, int x, int y, int z, int level) {
        int s = section(x, y, z);
        byte[] a = light[s];
        if (a == DARK || a == SKY) light[s] = a = a.clone();
        a[local(x, y, z)] = (byte) level;
    }

    /** Daylight falling straight down one 16 by 16 column of sections. */
    private void skyColumn(int cx, int cz) {
        byte[] level = new byte[256];
        int[] above = new int[256];  // state in the cell above, or -1
        Arrays.fill(level, (byte) 15);
        Arrays.fill(above, -1);
        boolean open = true;  // nothing has touched this column's light yet
        for (int cy = sy - 1; cy >= 0; cy--) {
            int s = (cy * sz + cz) * sx + cx;
            char[] c = cells[s];
            if (c == null && open) { sky[s] = SKY; continue; }
            byte[] out = new byte[SECTION];
            int left = 0;
            open = false;
            for (int y = 15; y >= 0; y--)
                for (int i = 0; i < 256; i++) {
                    int state = c == null ? -1 : c[y << 8 | i] - 1;
                    if (level[i] > 0) {
                        if (blocked(above[i], state, 0)) level[i] = 0;
                        else if (state >= 0 && states[state].dims() != 0) level[i]--;
                    }
                    above[i] = state;
                    out[y << 8 | i] = level[i];
                    left |= level[i];
                }
            if (left != 0) sky[s] = out;
        }
    }

    /** Only lit cells with a dimmer neighbour can spread, which leaves out nearly all of the open air. */
    private void seedSky(Queue queue) {
        for (int cy = 0, s = 0; cy < sy; cy++)
            for (int cz = 0; cz < sz; cz++)
                for (int cx = 0; cx < sx; cx++, s++) {
                    byte[] a = sky[s];
                    if (a == DARK) continue;
                    for (int i = 0; i < SECTION; i++) {
                        int x = i & 15, z = i >> 4 & 15, y = i >> 8;
                        if (a == SKY && x > 0 && x < 15 && z > 0 && z < 15 && y > 0 && y < 15) { i += 14 - x; continue; }
                        x += cx << 4; y += cy << 4; z += cz << 4;
                        if (a[i] < 2 || !inside(x, y, z)) continue;
                        for (int d = 0; d < 6; d++) {
                            int X = x + STEP_X[d], Y = y + STEP_Y[d], Z = z + STEP_Z[d];
                            if (!inside(X, Y, Z) || sky[section(X, Y, Z)][local(X, Y, Z)] + 1 >= a[i]) continue;
                            if (blocked(cell(x, y, z), cell(X, Y, Z), d)) continue;
                            queue.add(x, y, z);
                            break;
                        }
                    }
                }
    }

    private void flood(byte[][] light, Queue queue) {
        while (!queue.isEmpty()) {
            long at = queue.remove();
            int x = Queue.x(at), y = Queue.y(at), z = Queue.z(at);
            int level = light[section(x, y, z)][local(x, y, z)], from = cell(x, y, z);
            if (level < 2) continue;
            for (int d = 0; d < 6; d++) {
                int X = x + STEP_X[d], Y = y + STEP_Y[d], Z = z + STEP_Z[d];
                if (!inside(X, Y, Z) || light[section(X, Y, Z)][local(X, Y, Z)] + 1 >= level || blocked(from, cell(X, Y, Z), d)) continue;
                set(light, X, Y, Z, level - 1);
                queue.add(X, Y, Z);
            }
        }
    }

    /** A growing ring, so a flood only holds its frontier. */
    private static final class Queue {
        private long[] ring = new long[1 << 12];
        private int head, size;

        static int x(long v) { return (int) (v & 0x1FFFFF); }
        static int y(long v) { return (int) (v >> 21 & 0x1FFFFF); }
        static int z(long v) { return (int) (v >> 42); }
        boolean isEmpty() { return size == 0; }

        void add(int x, int y, int z) {
            if (size == ring.length) {
                long[] grown = new long[Math.multiplyExact(size, 2)];
                System.arraycopy(ring, head, grown, 0, size - head);
                System.arraycopy(ring, 0, grown, size - head, head);
                ring = grown;
                head = 0;
            }
            ring[head + size++ & ring.length - 1] = (long) z << 42 | (long) y << 21 | x;
        }

        long remove() {
            long v = ring[head];
            head = head + 1 & ring.length - 1;
            size--;
            return v;
        }
    }
}
