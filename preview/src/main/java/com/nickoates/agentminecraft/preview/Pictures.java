package com.nickoates.agentminecraft.preview;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.List;

import javax.imageio.ImageIO;

/** Small 2D operations shared by texture previews and post-effect inputs. */
final class Pictures {
    static BufferedImage image(Path file) throws IOException {
        BufferedImage image = ImageIO.read(file.toFile());
        if (image == null) throw new IOException("Unreadable image: " + file);
        checkSize(image.getWidth(), image.getHeight());
        return image;
    }

    static void checkSize(int w, int h) {
        if (w < 1 || h < 1 || w > 8192 || h > 8192 || (long) w * h > 16777216)
            throw new IllegalArgumentException("Image size exceeds 8192 per side or 16 megapixels");
    }

    static BufferedImage texture(Assets assets, String value, int scale, int frame)
            throws IOException {
        BufferedImage original;
        if (value.endsWith(".png")) original = image(Path.of(value));
        else {
            byte[] data = assets.read("textures", value, ".png");
            if (data == null) throw new IOException("Missing texture: " + value);
            original = ImageIO.read(new ByteArrayInputStream(data));
            if (original == null) throw new IOException("Invalid texture: " + value);
        }
        int w = original.getWidth(), h = original.getHeight();
        checkSize(w, h);
        if (frame >= 0) {
            if (h % w != 0 || frame >= h / w)
                throw new IOException("Frame outside vertical strip of " + w + "px squares");
            original = original.getSubimage(0, w * frame, w, w);
            h = w;
        }
        checkSize(w * scale, h * scale);
        var result = new BufferedImage(w * scale, h * scale, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = result.createGraphics();
        try {
            g.setComposite(AlphaComposite.Src);
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION,
                    RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
            g.drawImage(original, 0, 0, w * scale, h * scale, null);
        } finally {
            g.dispose();
        }
        return result;
    }

    /** A flat image needs synthetic depth. Zero represents the sky in the reverse-Z buffer. */
    static void scene(BufferedImage image, Path stem, double meters) throws IOException {
        int w = image.getWidth(), h = image.getHeight();
        byte[] row = new byte[w * 4];
        var depth = ByteBuffer.allocate(row.length).order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < w; i++) depth.putFloat(meters == 0 ? 0 : (float) (0.05 / meters));
        try (var color = new BufferedOutputStream(Files.newOutputStream(Path.of(stem + ".rgba")));
                var z = new BufferedOutputStream(Files.newOutputStream(Path.of(stem + ".depth")))) {
            for (int y = h - 1; y >= 0; y--) {
                for (int x = 0; x < w; x++) {
                    int pixel = image.getRGB(x, y);
                    row[4 * x] = (byte) (pixel >> 16);
                    row[4 * x + 1] = (byte) (pixel >> 8);
                    row[4 * x + 2] = (byte) pixel;
                    row[4 * x + 3] = (byte) (pixel >>> 24);
                }
                color.write(row);
                z.write(depth.array());
            }
        }
    }

    static void sheet(Path folder, List<Integer> ticks, int w, int h, Path out) throws IOException {
        int columns = Math.min(3, ticks.size()), rows = Math.ceilDiv(ticks.size(), columns);
        double factor = Math.min(1, Math.min(500.0 / w, 360.0 / h));
        int width = Math.max(1, (int) Math.round(w * factor)),
                height = Math.max(1, (int) Math.round(h * factor));
        var result =
                new BufferedImage(
                        columns * width, rows * (height + 28), BufferedImage.TYPE_INT_RGB);
        var g = result.createGraphics();
        try {
            g.setColor(new Color(25, 26, 29));
            g.fillRect(0, 0, result.getWidth(), result.getHeight());
            g.setRenderingHint(
                    RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR);
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 14));
            g.setColor(Color.WHITE);
            for (int i = 0; i < ticks.size(); i++) {
                int x = i % columns * width, y = i / columns * (height + 28), tick = ticks.get(i);
                g.drawImage(image(folder.resolve(tick + ".png")), x, y, width, height, null);
                g.drawString("tick " + tick, x + 9, y + height + 19);
            }
        } finally {
            g.dispose();
        }
        ImageIO.write(result, "png", out.toFile());
    }
}
