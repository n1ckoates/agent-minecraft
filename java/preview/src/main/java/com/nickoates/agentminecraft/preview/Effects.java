package com.nickoates.agentminecraft.preview;

import com.google.gson.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * Starts EffectLab for world and block renders. The GPU backend must own its JVM's main thread on
 * macOS. Isolate game initialization and logs. Keep in step with the Go CLI's RunEffects, which
 * launches the worker for flat effects and pack checks.
 */
final class Effects {
    static JsonObject run(
            Path folder,
            Path client,
            Path pack,
            String backend,
            String chain,
            int w,
            int h,
            List<Integer> ticks,
            int start)
            throws Exception {
        var args = new ArrayList<String>();
        args.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        if (System.getProperty("os.name").startsWith("Mac")) args.add("-XstartOnFirstThread");
        args.addAll(
                List.of(
                        "-Dapple.awt.UIElement=true",
                        "--enable-native-access=ALL-UNNAMED",
                        "-cp",
                        System.getProperty("java.class.path"),
                        "com.nickoates.agentminecraft.preview.EffectLab",
                        backend,
                        client.toString(),
                        pack == null ? "-" : pack.toString(),
                        chain,
                        "" + w,
                        "" + h,
                        ticks.stream().map(Object::toString).collect(Collectors.joining(",")),
                        "" + start,
                        "-1"));
        var process = new ProcessBuilder(args).directory(folder.toFile()).redirectErrorStream(true);
        process.environment().put("SDL_MAC_BACKGROUND_APP", "1");
        Path log = folder.resolve("worker.log");
        var worker = process.redirectOutput(log.toFile()).start();
        try {
            if (!worker.waitFor(180, TimeUnit.SECONDS))
                throw new IOException("Shader worker timed out");
            Path details = folder.resolve("info.json");
            if (worker.exitValue() != 0 || !Files.isRegularFile(details)) {
                var lines = Files.readAllLines(log);
                var errors =
                        lines.stream()
                                .filter(
                                        s ->
                                                s.contains("FAILED")
                                                        || s.contains("ERROR")
                                                        || s.contains("Exception")
                                                        || s.contains("Caused by"))
                                .limit(15)
                                .toList();
                if (errors.isEmpty())
                    errors = lines.subList(Math.max(0, lines.size() - 12), lines.size());
                throw new IOException(
                        "Shader worker failed (" + backend + ")\n" + String.join("\n", errors));
            }
            return JsonParser.parseString(Files.readString(details)).getAsJsonObject();
        } finally {
            if (worker.isAlive()) worker.destroyForcibly();
        }
    }
}
