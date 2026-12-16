package com.nickoates.agentminecraft.preview;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.file.*;
import java.util.List;

import javax.imageio.ImageIO;

/** Image checks and tick contact sheets for world post effects. */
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
