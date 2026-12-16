package com.nickoates.agentminecraft;

import java.awt.*;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferByte;
import java.io.*;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Locale;

import javax.imageio.ImageIO;

/** Select representative frames after recording, with bounded memory even for long clips. */
final class ContactSheet {
    private static final int W = 320, H = 180, MAX = 18;

    private record Tile(double time, byte[] pixels) {}

    private final ArrayList<Tile> tiles = new ArrayList<>();

    static int generate(String binary, Path video, Path output, int fps) throws IOException {
        int rate = Math.min(fps, 8);
        var ff =
                new ProcessBuilder(
                                binary,
                                "-nostdin",
                                "-loglevel",
                                "error",
                                "-i",
                                video.toString(),
                                "-vf",
                                "fps="
                                        + rate
                                        + ":round=up,scale=320:180:force_original_aspect_ratio=decrease,pad=320:180:(ow-iw)/2:(oh-ih)/2",
                                "-an",
                                "-f",
                                "rawvideo",
                                "-pix_fmt",
                                "bgr24",
                                "pipe:1")
                        .redirectError(ProcessBuilder.Redirect.INHERIT)
                        .start();
        var sheet = new ContactSheet();
        try (InputStream in = ff.getInputStream()) {
            byte[] frame = new byte[W * H * 3];
            for (int i = 0; ; i++) {
                int n = in.readNBytes(frame, 0, frame.length);
                if (n == 0) break;
                if (n != frame.length) throw new EOFException("Partial video frame");
                sheet.accept(i / (double) rate, frame);
            }
            if (ff.waitFor() != 0 || sheet.tiles.isEmpty())
                throw new IOException("No decoded frames");
            sheet.write(output);
            return sheet.tiles.size();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException(e);
        } finally {
            ff.destroyForcibly();
        }
    }

    int size() {
        return tiles.size();
    }

    void accept(double time, byte[] pixels) {
        if (!tiles.isEmpty() && difference(tiles.getLast().pixels, pixels) < 0.05) return;
        tiles.add(new Tile(time, pixels.clone()));
        if (tiles.size() > MAX) {
            // Preserve the opening and latest images, prune the most redundant neighbor.
            double smallest = Double.POSITIVE_INFINITY;
            int remove = 1;
            for (int i = 1; i < tiles.size() - 1; i++) {
                Tile left = tiles.get(i - 1), mid = tiles.get(i), right = tiles.get(i + 1);
                double score =
                        Math.min(
                                        difference(left.pixels, mid.pixels),
                                        difference(mid.pixels, right.pixels))
                                * Math.sqrt(right.time - left.time);
                if (score < smallest) {
                    smallest = score;
                    remove = i;
                }
            }
            tiles.remove(remove);
        }
    }

    static double difference(byte[] a, byte[] b) {
        int changed = 0, total = 0;
        for (int i = 0; i < a.length; i += 3 * 11) {
            total++;
            int delta = 0;
            for (int c = i; c < i + 3; c++)
                delta = Math.max(delta, Math.abs((a[c] & 255) - (b[c] & 255)));
            // A short title or HUD message can be the entire event on an otherwise still frame.
            if (delta >= 24) changed += delta >= 120 ? 9 : 1;
        }
        return Math.min(1, changed / (double) total);
    }

    private void write(Path out) throws IOException {
        int columns = Math.min(3, tiles.size()), rows = Math.ceilDiv(tiles.size(), columns);
        var sheet = new BufferedImage(columns * W, rows * (H + 24), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        try {
            g.setColor(new Color(22, 24, 29));
            g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
            g.setFont(new Font(Font.MONOSPACED, Font.BOLD, 13));
            g.setColor(Color.WHITE);
            var tile = new BufferedImage(W, H, BufferedImage.TYPE_3BYTE_BGR);
            byte[] data = ((DataBufferByte) tile.getRaster().getDataBuffer()).getData();
            for (int i = 0; i < tiles.size(); i++) {
                Tile t = tiles.get(i);
                int x = i % columns * W, y = i / columns * (H + 24);
                System.arraycopy(t.pixels, 0, data, 0, data.length);
                g.drawImage(tile, x, y, null);
                g.drawString(
                        String.format(Locale.ROOT, "%02d:%06.3f", (int) (t.time / 60), t.time % 60),
                        x + 9,
                        y + H + 17);
            }
        } finally {
            g.dispose();
        }
        ImageIO.write(sheet, "png", out.toFile());
    }
}
