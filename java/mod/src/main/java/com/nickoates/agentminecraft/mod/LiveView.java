package com.nickoates.agentminecraft.mod;

import com.mojang.blaze3d.platform.NativeImage;
import java.awt.image.BufferedImage;
import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.util.concurrent.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageOutputStream;
import net.minecraft.client.Minecraft;
import net.minecraft.client.Screenshot;

/** A viewer requests one JPEG per connection. No control queue traffic or idle readbacks. */
final class LiveView {
    private static volatile CompletableFuture<byte[]> pending;
    private static volatile boolean busy;
    private static long next;

    private LiveView() {}

    static void start(Path path) {
        Thread.ofPlatform()
                .daemon()
                .name("agent-view")
                .start(() -> {
                    try (var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
                        Files.deleteIfExists(path);
                        server.bind(UnixDomainSocketAddress.of(path));
                        while (true) {
                            try (var client = server.accept()) {
                                var frame = new CompletableFuture<byte[]>();
                                pending = frame;
                                Channels.newOutputStream(client)
                                        .write(frame.get(3, TimeUnit.SECONDS));
                            } catch (IOException | ExecutionException | TimeoutException ignored) {
                                // A browser may close the connection at any point.
                            } finally {
                                pending = null;
                            }
                        }
                    } catch (IOException e) {
                        System.err.println("Dashboard unavailable: " + e);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
    }

    static void render(Minecraft mc) {
        var frame = pending;
        if (frame == null || busy || frame.isDone() || System.nanoTime() < next) return;
        next = System.nanoTime() + 125_000_000L;
        busy = true;
        try {
            Screenshot.takeScreenshot(
                    mc.gameRenderer.mainRenderTarget(),
                    image ->
                            Thread.startVirtualThread(() -> {
                                try (image) {
                                    frame.complete(jpeg(image));
                                } catch (Exception e) {
                                    frame.completeExceptionally(e);
                                } finally {
                                    busy = false;
                                }
                            }));
        } catch (RuntimeException e) {
            busy = false;
            frame.completeExceptionally(e);
        }
    }

    private static byte[] jpeg(NativeImage image) throws IOException {
        int w = image.getWidth(), h = image.getHeight();
        int width = Math.min(w, 960), height = Math.max(1, h * width / w);
        var rgb = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < height; y++)
            for (int x = 0; x < width; x++)
                rgb.setRGB(x, y, image.getPixel(x * w / width, y * h / height));
        var bytes = new ByteArrayOutputStream();
        try (var out = new MemoryCacheImageOutputStream(bytes)) {
            ImageIO.write(rgb, "jpg", out);
        }
        return bytes.toByteArray();
    }
}
