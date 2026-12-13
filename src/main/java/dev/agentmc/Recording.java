package dev.agentmc;

import com.google.gson.JsonObject;

import java.io.*;
import java.nio.file.*;
import java.util.List;
import java.util.concurrent.TimeUnit;

record Recording(Path output, int fps, boolean sheet) {
    static String ffmpeg(Path root) {
        String override = System.getenv("AGENT_MINECRAFT_FFMPEG");
        if (override != null && !override.isBlank())
            return Path.of(override).toAbsolutePath().toString();
        Path cached = root.resolve(".runtime/bin/ffmpeg");
        return Files.isExecutable(cached) ? cached.toString() : "ffmpeg";
    }

    static Recording parse(List<String> args) {
        if (args.size() < 3 || !args.get(1).equals("start"))
            throw new IllegalArgumentException(Main.HELP);
        Path output = Path.of(args.get(2)).toAbsolutePath().normalize();
        if (!(output.toString().endsWith(".mp4") || output.toString().endsWith(".webm")))
            throw new IllegalArgumentException("Expected .mp4 or .webm");
        int fps = 30;
        boolean sheet = false;
        for (int i = 3; i < args.size(); i++) {
            switch (args.get(i)) {
                case "--fps" -> {
                    if (++i == args.size()) throw new IllegalArgumentException("Missing FPS");
                    fps = Integer.parseInt(args.get(i));
                    if (fps < 1 || fps > 60) throw new IllegalArgumentException("FPS must be 1–60");
                }
                case "--contact-sheet" -> sheet = true;
                default -> throw new IllegalArgumentException(Main.HELP);
            }
        }
        return new Recording(output, fps, sheet);
    }

    List<String> start(String binary) throws Exception {
        Files.createDirectories(output.getParent());
        if (Files.isDirectory(output)) throw new IOException("Destination is a directory");
        Process test =
                new ProcessBuilder(binary, "-version")
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                        .redirectError(ProcessBuilder.Redirect.DISCARD)
                        .start();
        if (!test.waitFor(5, TimeUnit.SECONDS) || test.exitValue() != 0) {
            test.destroyForcibly();
            throw new IOException(
                    "Cannot run "
                            + binary
                            + ". Set AGENT_MINECRAFT_FFMPEG to a working executable before launch");
        }
        return List.of("record", "start", output.toString(), "" + fps, "" + sheet);
    }

    static void finish(JsonObject info, Path session, String binary) throws IOException {
        Path dest = Path.of(info.get("path").getAsString());
        String file = info.remove("file").getAsString();
        if (!file.matches("video-[0-9]+[.](mp4|webm)")
                || !dest.isAbsolute()
                || !dest.toString().endsWith(file.substring(file.lastIndexOf('.'))))
            throw new IOException("Unexpected recording path");
        Files.move(session.resolve(file), dest, StandardCopyOption.REPLACE_EXISTING);
        if (info.remove("contactSheet").getAsBoolean()) {
            Path sheet =
                    dest.resolveSibling(
                            dest.getFileName()
                                    .toString()
                                    .replaceFirst("[.](mp4|webm)$", "-contact.png"));
            try {
                int count = ContactSheet.generate(binary, dest, sheet, info.get("fps").getAsInt());
                info.addProperty("contactSheet", sheet.toString());
                info.addProperty("thumbnails", count);
            } catch (IOException e) {
                throw new IOException(
                        "Video saved to " + dest + " but contact sheet failed: " + e, e);
            }
        }
    }
}
