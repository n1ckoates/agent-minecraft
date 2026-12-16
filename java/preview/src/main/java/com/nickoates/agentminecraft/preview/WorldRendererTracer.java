package com.nickoates.agentminecraft.preview;

import static com.nickoates.agentminecraft.preview.WorldRendererScene.*;

import java.util.Arrays;

/** Casts single rays through a scene. Each thread owns one; a result stays in its fields until the next ray. */
final class WorldRendererTracer {
    float red, green, blue;
    float distance;  // to the first mostly opaque surface, or 0

    private final WorldRendererScene s;
    private final boolean night, fullbright;
    private final float brightness, eyeX, eyeY, eyeZ;

    private int hits;
    private float[] hitT = new float[16], hitAlpha = new float[16];
    private int[] hitQuad = new int[16], hitRef = new int[16], hitTexel = new int[16];

    private final float[] nearBlock = new float[9], nearSky = new float[9], nearOpen = new float[9];
    private final boolean[] nearSolid = new boolean[9];
    private float lightR, lightG, lightB;

    WorldRendererTracer(WorldRendererScene scene, WorldView view) {
        s = scene;
        night = view.night(); fullbright = view.fullbright(); brightness = (float) view.brightness();
        // Subtracting first keeps full precision far from the world origin.
        eyeX = (float) (view.x() - scene.ox); eyeY = (float) (view.y() - scene.oy); eyeZ = (float) (view.z() - scene.oz);
    }

    void trace(float dx, float dy, float dz) {
        red = green = blue = distance = 0;
        final float ex = eyeX, ey = eyeY, ez = eyeZ;
        final int nx = s.nx, ny = s.ny, nz = s.nz;
        boolean flatX = Math.abs(dx) < 1e-9f, flatY = Math.abs(dy) < 1e-9f, flatZ = Math.abs(dz) < 1e-9f;
        float tin = 0, tout = 1e9f;
        if (flatX) { if (ex < 0 || ex >= nx) tout = -1; }
        else { float a = -ex / dx, b = (nx - ex) / dx; tin = Math.max(tin, Math.min(a, b)); tout = Math.min(tout, Math.max(a, b)); }
        if (flatY) { if (ey < 0 || ey >= ny) tout = -1; }
        else { float a = -ey / dy, b = (ny - ey) / dy; tin = Math.max(tin, Math.min(a, b)); tout = Math.min(tout, Math.max(a, b)); }
        if (flatZ) { if (ez < 0 || ez >= nz) tout = -1; }
        else { float a = -ez / dz, b = (nz - ez) / dz; tin = Math.max(tin, Math.min(a, b)); tout = Math.min(tout, Math.max(a, b)); }
        if (tin >= tout) { background(dx, dy, dz, 1); return; }

        float begin = tin + 1e-4f;
        int cx = Math.clamp(floor(ex + dx * begin), 0, nx - 1);
        int cy = Math.clamp(floor(ey + dy * begin), 0, ny - 1);
        int cz = Math.clamp(floor(ez + dz * begin), 0, nz - 1);
        int stepX = dx > 0 ? 1 : -1, stepY = dy > 0 ? 1 : -1, stepZ = dz > 0 ? 1 : -1;
        float deltaX = flatX ? 1e9f : Math.abs(1 / dx), deltaY = flatY ? 1e9f : Math.abs(1 / dy), deltaZ = flatZ ? 1e9f : Math.abs(1 / dz);
        float nextX = flatX ? 1e9f : (cx + (dx > 0 ? 1 : 0) - ex) / dx;
        float nextY = flatY ? 1e9f : (cy + (dy > 0 ? 1 : 0) - ey) / dy;
        float nextZ = flatZ ? 1e9f : (cz + (dz > 0 ? 1 : 0) - ez) / dz;
        float left = 1;
        final int[][] sections = s.refStart;
        int[] starts = sections[s.section(cx, cy, cz)];
        while (true) {
            int axis = nextX < nextY ? (nextX < nextZ ? 0 : 2) : (nextY < nextZ ? 1 : 2);
            float leave = axis == 0 ? nextX : axis == 1 ? nextY : nextZ;
            if (starts != null) {
                int at = local(cx, cy, cz), from = starts[at], to = starts[at + 1];
                if (from < to) {
                    collect(from, to, dx, dy, dz, Math.max(tin - 1e-4f, .02f), leave + 1e-4f);
                    for (int i = 0; i < hits; i++) {
                        float alpha = hitAlpha[i], t = hitT[i];
                        if (distance == 0 && alpha > .5f) distance = t;
                        int q = hitQuad[i], f = q * QF, texel = hitTexel[i];
                        byte[] px = s.texels[s.quadI[q * QI + TEX]];
                        shade(q, hitRef[i], ex + dx * t, ey + dy * t, ez + dz * t);
                        float part = left * alpha;
                        red += (px[texel] & 255) / 255f * s.quadF[f + TINT] * lightR * part;
                        green += (px[texel + 1] & 255) / 255f * s.quadF[f + TINT + 1] * lightG * part;
                        blue += (px[texel + 2] & 255) / 255f * s.quadF[f + TINT + 2] * lightB * part;
                        left *= 1 - alpha;
                        if (left < .01f) return;
                    }
                }
            }
            tin = leave;
            boolean crossed;
            if (axis == 0) {
                cx += stepX; nextX += deltaX;
                if (cx < 0 || cx >= nx) break;
                crossed = (cx & 15) == (stepX > 0 ? 0 : 15);
            } else if (axis == 1) {
                cy += stepY; nextY += deltaY;
                if (cy < 0 || cy >= ny) break;
                crossed = (cy & 15) == (stepY > 0 ? 0 : 15);
            } else {
                cz += stepZ; nextZ += deltaZ;
                if (cz < 0 || cz >= nz) break;
                crossed = (cz & 15) == (stepZ > 0 ? 0 : 15);
            }
            if (crossed) starts = sections[s.section(cx, cy, cz)];
        }
        background(dx, dy, dz, left);
    }

    /** Gathers one cell's surfaces along the ray, nearest first. */
    private void collect(int from, int to, float dx, float dy, float dz, float near, float far) {
        hits = 0;
        final float[] qf = s.quadF;
        final int[] refs = s.refs;
        for (int ref = from; ref < to; ref++) {
            int r = ref * 4, model = refs[r];
            float ox = eyeX - refs[r + 1], oy = eyeY - refs[r + 2], oz = eyeZ - refs[r + 3];
            for (int q = s.modelStart[model], end = s.modelStart[model + 1]; q < end; q++) {
                int f = q * QF;
                float nx = qf[f + N], ny = qf[f + N + 1], nz = qf[f + N + 2];
                float facing = nx * dx + ny * dy + nz * dz;
                if (facing >= -1e-7f) continue;
                float px = qf[f], py = qf[f + 1], pz = qf[f + 2];
                float t = (nx * (px - ox) + ny * (py - oy) + nz * (pz - oz)) / facing;
                if (t < near || t > far) continue;
                float x = ox + dx * t - px, y = oy + dy * t - py, z = oz + dz * t - pz;
                float a = (x * qf[f + EU] + y * qf[f + EU + 1] + z * qf[f + EU + 2]) / qf[f + LU];
                if (!(a >= 0 && a <= 1)) continue;
                float b = (x * qf[f + EV] + y * qf[f + EV + 1] + z * qf[f + EV + 2]) / qf[f + LV];
                if (!(b >= 0 && b <= 1) || culled(q, r)) continue;
                int tex = s.quadI[q * QI + TEX], w = s.texW[tex], h = s.texH[tex];
                float u = qf[f + UV] + a * qf[f + UV + 2] + b * qf[f + UV + 4], v = qf[f + UV + 1] + a * qf[f + UV + 3] + b * qf[f + UV + 5];
                int texel = (Math.clamp(floor(v * h), 0, h - 1) * w + Math.clamp(floor(u * w), 0, w - 1)) * 4;
                int alpha = s.texels[tex][texel + 3] & 255;
                if (alpha >= 26) add(t, q, r, texel, s.partial[tex] ? alpha / 255f : 1);
            }
        }
    }

    /** Coplanar layers, such as grass over dirt, show the one the client draws last. */
    private void add(float t, int quad, int ref, int texel, float alpha) {
        if (hits == hitT.length) {
            int n = hits * 2;
            hitT = Arrays.copyOf(hitT, n); hitAlpha = Arrays.copyOf(hitAlpha, n);
            hitQuad = Arrays.copyOf(hitQuad, n); hitRef = Arrays.copyOf(hitRef, n); hitTexel = Arrays.copyOf(hitTexel, n);
        }
        int i = hits++;
        for (; i > 0 && t <= hitT[i - 1] + 1e-5f; i--) {
            hitT[i] = hitT[i - 1]; hitAlpha[i] = hitAlpha[i - 1];
            hitQuad[i] = hitQuad[i - 1]; hitRef[i] = hitRef[i - 1]; hitTexel[i] = hitTexel[i - 1];
        }
        hitT[i] = t; hitAlpha[i] = alpha; hitQuad[i] = quad; hitRef[i] = ref; hitTexel[i] = texel;
    }

    /** Whether the client would have dropped this face: hidden between panes of the same glass, or inside a fluid. */
    private boolean culled(int quad, int r) {
        int cull = s.quadI[quad * QI + CULL];
        if (cull < 0) return false;
        int x = s.refs[r + 1], y = s.refs[r + 2], z = s.refs[r + 3];
        int X = x + STEP_X[cull], Y = y + STEP_Y[cull], Z = z + STEP_Z[cull];
        if (!s.inside(X, Y, Z)) return false;
        int next = s.cell(X, Y, Z);
        if (next < 0) return false;
        int fluid = s.quadI[quad * QI + FLUID];
        if (fluid != 0) return s.stateFluid[next] == fluid || cull != 1 && s.opaque[next];
        int own = s.cell(x, y, z);
        return s.same[own] && s.stateName[next] == s.stateName[own];
    }

    /** Smooth block and sky light with corner occlusion and per-face shade, left in the light fields. */
    private void shade(int quad, int r, float px, float py, float pz) {
        final float[] qf = s.quadF;
        final int[] qi = s.quadI;
        int f = quad * QF, i = quad * QI, rx = s.refs[r + 1], ry = s.refs[r + 2], rz = s.refs[r + 3];
        float shade = qf[f + SHADE];
        if (qi[i + AO] < 0) {  // the client lights code-drawn blocks and entities once, however far they reach
            boolean fixed = qi[i + AO] == -2;  // a display's brightness override, held as block | sky << 4
            int c = fixed ? qi[i + GLOW] : s.sample(rx, ry, rz);
            lightmap(Math.max(c & 15, fixed ? 0 : qi[i + GLOW]), c >> 4 & 15, shade);
            return;
        }
        int x = floor(px - qf[f + N] * 1e-3f), y = floor(py - qf[f + N + 1] * 1e-3f), z = floor(pz - qf[f + N + 2] * 1e-3f);
        int facing = qi[i + FACING], axis = facing < 2 ? 1 : facing < 4 ? 2 : 0, sign = (facing & 1) != 0 ? 1 : -1;
        int ax = axis == 0 ? sign : 0, ay = axis == 1 ? sign : 0, az = axis == 2 ? sign : 0;
        boolean flat = Math.abs(qf[f + N + axis]) > .999f;
        if (flat) {
            float local = axis == 0 ? px - rx : axis == 1 ? py - ry : pz - rz;
            if (Math.abs(local - floor(local + .5f)) < 2e-3f && (s.sample(x + ax, y + ay, z + az) & 256) == 0) { x += ax; y += ay; z += az; }
        }
        int centre = s.sample(x, y, z);
        float block = centre & 15, sky = centre >> 4 & 15, occlusion = 1;
        if (flat && qi[i + AO] != 0 && qi[i + GLOW] == 0) {
            // The two axes across the face: y and z, x and z, or x and y.
            float fu = axis == 0 ? py - y : px - x, fv = axis == 2 ? py - y : pz - z;
            fu = Math.clamp(fu, 0f, 1f); fv = Math.clamp(fv, 0f, 1f);
            for (int a = 0, n = 0; a < 3; a++)
                for (int b = 0; b < 3; b++, n++) {
                    int c = axis == 0 ? s.sample(x, y + a - 1, z + b - 1) : axis == 1 ? s.sample(x + a - 1, y, z + b - 1) : s.sample(x + a - 1, y + b - 1, z);
                    boolean solid = (c & 256) != 0, borrow = solid || (c & 255) == 0;
                    nearBlock[n] = borrow ? block : c & 15;
                    nearSky[n] = borrow ? sky : c >> 4 & 15;
                    nearOpen[n] = solid ? .2f : 1;
                    nearSolid[n] = solid;
                }
            nearOpen[4] = 1;
            block = sky = occlusion = 0;
            for (int a = 0; a < 2; a++)
                for (int b = 0; b < 2; b++) {
                    int side = a * 6 + 1, other = 3 + b * 2, corner = nearSolid[side] && nearSolid[other] ? side : a * 6 + b * 2;
                    float w = (a != 0 ? fu : 1 - fu) * (b != 0 ? fv : 1 - fv) / 4;
                    block += w * (nearBlock[4] + nearBlock[side] + nearBlock[other] + nearBlock[corner]);
                    sky += w * (nearSky[4] + nearSky[side] + nearSky[other] + nearSky[corner]);
                    occlusion += w * (nearOpen[4] + nearOpen[side] + nearOpen[other] + nearOpen[corner]);
                }
        }
        if (qi[i + FLUID] == 2) { lightR = lightG = lightB = 1; return; }
        lightmap(Math.max(block, qi[i + GLOW]), sky, shade * occlusion);
    }

    /** The client's lightmap: block light is warm and falls off steeply, night sky light is dim and blue. */
    private void lightmap(float block, float sky, float scale) {
        if (fullbright) { lightR = lightG = lightB = scale; return; }
        float b = curve(block) * 1.45f, k = curve(sky) * (night ? .24f : 1);
        lightR = gamma(b + (night ? .62f : 1) * k) * scale;
        lightG = gamma(b * ((b * .6f + .4f) * .6f + .4f) + (night ? .68f : 1) * k) * scale;
        lightB = gamma(b * (b * b * .6f + .4f) + k) * scale;
    }

    private static float curve(float level) {
        float l = Math.clamp(level / 15, 0f, 1f);
        return l / (4 - 3 * l);
    }

    private float gamma(float v) {
        v = Math.clamp(v * (1 - .04f) + .75f * .04f, 0f, 1f);
        float i = 1 - v;
        return v * (1 - brightness) + (1 - i * i * i * i) * brightness;
    }

    private void background(float dx, float dy, float dz, float left) {
        float t = dy < 0 ? Math.min(1, -dy * 6) : (float) Math.sqrt(Math.min(dy, 1));
        if (night) {
            red += left * (.085f * (1 - t) + (dy < 0 ? .03f : .015f) * t);
            green += left * (.10f * (1 - t) + (dy < 0 ? .035f : .018f) * t);
            blue += left * (.17f * (1 - t) + (dy < 0 ? .05f : .045f) * t);
        } else {
            red += left * (.75f * (1 - t) + (dy < 0 ? .55f : .47f) * t);
            green += left * (.85f * (1 - t) + (dy < 0 ? .62f : .65f) * t);
            blue += left * (1 - t + (dy < 0 ? .70f : 1) * t);
        }
    }

    private static int floor(float v) {
        int i = (int) v;
        return v < i ? i - 1 : i;
    }
}
