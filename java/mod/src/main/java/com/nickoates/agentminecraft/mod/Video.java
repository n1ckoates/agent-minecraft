package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonObject;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.buffers.GpuBuffer;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** GPU copies are scheduled at render time. Only the encoder worker ever waits on FFmpeg. */
final class Video {
    // A frame hands its pooled buffer to the encoder without copying. Frames are never compared.
    @SuppressWarnings("ArrayRecordComponent")
    private record Frame(int index, byte[] rgba) {}

    private final BlockingQueue<byte[]> free = new ArrayBlockingQueue<>(4);
    private final BlockingQueue<Frame> frames = new ArrayBlockingQueue<>(4);
    private final AtomicInteger reading = new AtomicInteger();
    private final CompletableFuture<JsonObject> result = new CompletableFuture<>();
    private final int width, height, fps;
    private final Path file;
    private final String destination;
    private final boolean sheet;
    private final Process encoder;
    private final long started;
    private volatile int end = -1;
    private volatile String failure;
    private int last = -1;

    Video(RenderTarget target, Path session, String path, int fps, boolean sheet)
            throws IOException {
        width = target.width;
        height = target.height;
        this.fps = fps;
        this.sheet = sheet;
        destination = path;
        boolean webm = path.endsWith(".webm");
        if (!webm && !path.endsWith(".mp4"))
            throw new IllegalArgumentException("Expected .mp4 or .webm");
        int size = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        if (size < 1 || size > 64 * 1024 * 1024)
            throw new IllegalArgumentException("Unsupported framebuffer size");
        for (int i = 0; i < 4; i++) free.add(new byte[size]);
        file = Files.createTempFile(session, "video-", webm ? ".webm" : ".mp4");
        var cmd =
                new ArrayList<>(
                        List.of(
                                System.getProperty("agent.ffmpeg", "ffmpeg"),
                                "-hide_banner",
                                "-loglevel",
                                "error",
                                "-y",
                                "-f",
                                "rawvideo",
                                "-pixel_format",
                                "rgba",
                                "-video_size",
                                width + "x" + height,
                                "-framerate",
                                "" + fps,
                                "-i",
                                "pipe:0",
                                "-an",
                                "-vf",
                                "vflip,pad=ceil(iw/2)*2:ceil(ih/2)*2",
                                "-pix_fmt",
                                "yuv420p",
                                "-threads",
                                "4"));
        if (webm)
            cmd.addAll(
                    List.of(
                            "-c:v",
                            "libvpx",
                            "-deadline",
                            "realtime",
                            "-cpu-used",
                            "8",
                            "-b:v",
                            "5M"));
        else
            cmd.addAll(
                    List.of(
                            "-c:v",
                            "libx264",
                            "-preset",
                            "veryfast",
                            "-crf",
                            "18",
                            "-movflags",
                            "+faststart"));
        cmd.add(file.toString());
        try {
            encoder =
                    new ProcessBuilder(cmd)
                            .redirectError(ProcessBuilder.Redirect.INHERIT)
                            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                            .start();
        } catch (IOException e) {
            Files.deleteIfExists(file);
            throw e;
        }
        started = System.nanoTime();
        Thread.ofPlatform().daemon().name("agent-minecraft-video").start(this::encode);
    }

    JsonObject status() {
        var info = new JsonObject();
        info.addProperty("path", destination);
        info.addProperty("fps", fps);
        info.addProperty("width", width);
        info.addProperty("height", height);
        info.addProperty("contactSheet", sheet);
        return info;
    }

    // Follow the game's screenshot readback path. Copy complete RGBA rows, leaving the
    // vertical flip to FFmpeg. A full pool skips sampling rather than blocking a frame.
    void render(RenderTarget target) {
        if (failure != null || end >= 0 || result.isDone()) return;
        int index = (int) ((System.nanoTime() - started) * fps / 1_000_000_000L);
        if (index <= last) return;
        if (width != target.width || height != target.height) {
            failure = "Window resized during recording. Keep its size fixed.";
            return;
        }
        byte[] pixels = free.poll();
        if (pixels == null) return;
        last = index;
        reading.incrementAndGet();
        try {
            var texture = target.getColorTexture();
            if (texture == null || texture.getFormat().blockSize() != 4)
                throw new IOException("Expected an RGBA framebuffer");
            var device = RenderSystem.getDevice();
            var buffer =
                    device.createBuffer(
                            () -> "agent-minecraft frame",
                            GpuBuffer.USAGE_MAP_READ | GpuBuffer.USAGE_COPY_DST,
                            pixels.length);
            try {
                device.createCommandEncoder().copyTextureToBuffer(texture, buffer, 0, 0);
                RenderSystem.queueFencedTask(() -> {
                    try (buffer;
                            var view = buffer.map(true, false)) {
                        view.data().get(pixels);
                        frames.add(new Frame(index, pixels));
                    } catch (Exception e) {
                        failure = e.toString();
                    } finally {
                        reading.decrementAndGet();
                    }
                });
            } catch (Exception e) {
                buffer.close();
                throw e;
            }
        } catch (Exception e) {
            failure = e.toString();
            reading.decrementAndGet();
        }
    }

    CompletableFuture<JsonObject> stop() {
        end = Math.max(last + 1, (int) Math.ceil((System.nanoTime() - started) * fps / 1e9));
        result.orTimeout(25, TimeUnit.SECONDS)
                .exceptionally(error -> {
                    failure = "Encoder timed out";
                    encoder.destroyForcibly();
                    return null;
                });
        return result;
    }

    private void encode() {
        int written = 0, captured = 0;
        byte[] previous = null;
        try {
            try (var out = encoder.getOutputStream()) {
                while (end < 0 || reading.get() > 0 || !frames.isEmpty()) {
                    if (failure != null) throw new IOException(failure);
                    if (!encoder.isAlive()) throw new IOException("FFmpeg stopped unexpectedly");
                    var frame = frames.poll(50, TimeUnit.MILLISECONDS);
                    if (frame == null) continue;
                    // Repeat the last rendered frame for missed time slots so the recording
                    // preserves real elapsed time even if the client renders below target FPS.
                    while (written < frame.index) {
                        out.write(previous == null ? frame.rgba : previous);
                        written++;
                    }
                    out.write(frame.rgba);
                    written++;
                    captured++;
                    if (previous != null) free.add(previous);
                    previous = frame.rgba;
                }
                if (failure != null) throw new IOException(failure);
                if (previous == null) throw new IOException("No rendered frames were captured");
                while (written < end) {
                    out.write(previous);
                    written++;
                }
            }
            if (!encoder.waitFor(15, TimeUnit.SECONDS) || encoder.exitValue() != 0)
                throw new IOException("FFmpeg failed to finalize recording");
            var info = status();
            info.addProperty("file", file.getFileName().toString());
            info.addProperty("frames", written);
            info.addProperty("capturedFrames", captured);
            info.addProperty("durationSeconds", written / (double) fps);
            result.complete(info);
        } catch (Exception e) {
            encoder.destroyForcibly();
            try {
                Files.deleteIfExists(file);
            } catch (IOException cleanup) {
                System.err.println("Could not delete partial recording " + file + ": " + cleanup);
            }
            var error = new JsonObject();
            error.addProperty("error", e + ". See session client.log");
            result.complete(error);
        }
    }
}
