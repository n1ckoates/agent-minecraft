package com.nickoates.agentminecraft.preview;

import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;

/** Renders a first-person PNG of an exported block grid, shaded the way the vanilla client lights blocks. */
public final class WorldRenderer {
    private static final float NEAR = .05f;

    private WorldRenderer() {}

    /**
     * @param tsv lines of x, y, z, block state and light 0..15, separated by tabs
     * @param sceneBase when not null, bottom-up colour and reverse-Z depth also go to {@code sceneBase.rgba} and {@code sceneBase.depth}
     */
    public static void render(Baked baked, Path tsv, WorldView view, Path output, Path sceneBase) throws Exception {
        check(view);
        long began = System.nanoTime();
        render(WorldRendererScene.load(baked, tsv, view), view, output, sceneBase, began);
    }

    /**
     * Draws another view of a loaded scene. The scene holds the blocks within {@code view.distance()} of the eye
     * it was loaded for, so a different eye or distance needs its own scene to match a single render.
     */
    static void render(WorldRendererScene scene, WorldView view, Path output, Path sceneBase) throws Exception {
        check(view);
        render(scene, view, output, sceneBase, System.nanoTime());
    }

    private static void render(WorldRendererScene scene, WorldView view, Path output, Path sceneBase, long began)
            throws Exception {
        int w = view.width(), h = view.height();
        // Rows are drawn straight into the image's own buffer, which is stored blue, green, red.
        BufferedImage image = new BufferedImage(w, h, BufferedImage.TYPE_3BYTE_BGR);
        byte[] bgr = ((DataBufferByte) image.getRaster().getDataBuffer()).getData();
        float[] depths = sceneBase == null ? null : new float[w * h];
        draw(scene, view, bgr, depths);

        try (OutputStream file = Files.newOutputStream(output); var stream = new MemoryCacheImageOutputStream(file)) {
            if (!ImageIO.write(image, "png", stream)) throw new IOException("no PNG writer is available");
        }
        if (sceneBase != null) writeScene(sceneBase, bgr, depths, w, h);
        System.err.printf("preview: rendered in %.1fs%n", (System.nanoTime() - began) / 1e9);
    }

    static void check(WorldView v) {
        boolean finite = Double.isFinite(v.x()) && Double.isFinite(v.y()) && Double.isFinite(v.z())
                && Double.isFinite(v.yaw()) && Double.isFinite(v.pitch());
        if (!finite || v.width() < 1 || v.height() < 1 || (long) v.width() * v.height() * 3 > Integer.MAX_VALUE - 8
                || v.samples() < 1 || v.samples() > 64 || !(v.fov() > 0 && v.fov() < 180) || !(v.distance() > 0)
                || !(v.brightness() >= 0 && v.brightness() <= 1))
            throw new IllegalArgumentException("a view value is out of range: " + v);
    }

    private static void draw(WorldRendererScene scene, WorldView view, byte[] bgr, float[] depths) throws Exception {
        int threads = Math.min(Runtime.getRuntime().availableProcessors(), view.height());
        AtomicInteger row = new AtomicInteger();
        Callable<Void> worker = () -> {
            WorldRendererTracer tracer = new WorldRendererTracer(scene, view);
            for (int y; (y = row.getAndIncrement()) < view.height(); ) drawRow(tracer, view, y, bgr, depths);
            return null;
        };
        List<Future<Void>> done = new ArrayList<>();
        try (var pool = Executors.newFixedThreadPool(threads, Thread.ofPlatform().daemon().name("preview-", 0).factory())) {
            try {
                done = pool.invokeAll(Collections.nCopies(threads, worker));
            } finally {
                row.set(view.height());  // an interrupted caller should not wait for the rest of the frame
            }
        }
        for (Future<Void> f : done) {
            try {
                f.get();
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception cause) throw cause;
                throw e;
            }
        }
    }

    private static void drawRow(WorldRendererTracer tracer, WorldView view, int y, byte[] bgr, float[] depths) {
        int w = view.width(), h = view.height(), aa = view.samples(), count = aa * aa;
        double yaw = Math.toRadians(view.yaw()), pitch = Math.toRadians(view.pitch());
        float fx = (float) (-Math.sin(yaw) * Math.cos(pitch)), fy = (float) -Math.sin(pitch), fz = (float) (Math.cos(yaw) * Math.cos(pitch));
        float rx = (float) -Math.cos(yaw), rz = (float) -Math.sin(yaw);
        float ux = -rz * fy, uy = rz * fx - rx * fz, uz = rx * fy;
        float scale = (float) Math.tan(Math.toRadians(view.fov()) / 2);
        for (int x = 0; x < w; x++) {
            float red = 0, green = 0, blue = 0;
            for (int s = 0; s < count; s++) {
                float px = (2 * (x + (s % aa + .5f) / aa) - w) / h * scale, py = (1 - 2 * (y + (s / aa + .5f) / aa) / h) * scale;
                float dx = fx + rx * px + ux * py, dy = fy + uy * py, dz = fz + rz * px + uz * py;
                float inverse = 1 / (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                dx *= inverse; dy *= inverse; dz *= inverse;
                tracer.trace(dx, dy, dz);
                if (depths != null && s == count / 2 && tracer.distance > 0)
                    depths[(h - 1 - y) * w + x] = Math.min(1f, NEAR / (tracer.distance * (dx * fx + dy * fy + dz * fz)));
                red += Math.min(tracer.red, 1f); green += Math.min(tracer.green, 1f); blue += Math.min(tracer.blue, 1f);
            }
            int at = (y * w + x) * 3;
            bgr[at] = (byte) Math.round(blue / count * 255);
            bgr[at + 1] = (byte) Math.round(green / count * 255);
            bgr[at + 2] = (byte) Math.round(red / count * 255);
        }
    }

    /** EffectLab consumes bottom-up colour and reverse-Z buffers, like the client. */
    private static void writeScene(Path base, byte[] bgr, float[] depths, int w, int h) throws IOException {
        ByteBuffer line = ByteBuffer.allocate(w * 4).order(ByteOrder.LITTLE_ENDIAN);
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(Path.of(base + ".depth")), 1 << 16)) {
            for (int y = 0; y < h; y++) {
                line.asFloatBuffer().put(depths, y * w, w);
                out.write(line.array());
            }
        }
        try (OutputStream out = new BufferedOutputStream(Files.newOutputStream(Path.of(base + ".rgba")), 1 << 16)) {
            byte[] rgba = line.array();
            for (int y = h - 1; y >= 0; y--) {
                for (int x = 0, from = y * w * 3, to = 0; x < w; x++, from += 3, to += 4) {
                    rgba[to] = bgr[from + 2]; rgba[to + 1] = bgr[from + 1]; rgba[to + 2] = bgr[from]; rgba[to + 3] = -1;
                }
                out.write(rgba);
            }
        }
    }
}
