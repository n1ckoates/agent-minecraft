package com.nickoates.agentminecraft.preview;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.*;

/** Lookup in a single directory or zipped pack layered over the release client JAR. */
public final class Assets implements AutoCloseable {
    private final ZipFile vanilla;
    private final Path directory;
    private ZipFile archive;
    private final Map<String, JsonObject> cache = new HashMap<>();

    public Assets(Path client, Path pack) throws IOException {
        directory = pack != null && Files.isDirectory(pack) ? pack.toRealPath() : null;
        vanilla = new ZipFile(client.toFile());
        try {
            if (pack != null && directory == null) archive = new ZipFile(pack.toFile());
        } catch (IOException e) {
            vanilla.close();
            throw e;
        }
    }

    public static String id(String value) {
        String qualified = value.contains(":") ? value : "minecraft:" + value;
        if (!qualified.matches("[a-z0-9_.-]+:[a-z0-9._/-]+")
                || qualified.contains("..")
                || qualified.contains(":/")
                || qualified.contains("//"))
            throw new IllegalArgumentException("Invalid resource ID: " + value);
        return qualified;
    }

    public byte[] read(String kind, String name, String ext) throws IOException {
        String[] parts = id(name).split(":", 2);
        String key = "assets/" + parts[0] + "/" + kind + "/" + parts[1] + ext;
        if (directory != null) {
            Path path = directory.resolve(key).normalize();
            if (Files.isRegularFile(path)) {
                if (!path.toRealPath().startsWith(directory))
                    throw new IOException("Asset outside pack: " + path);
                return Files.readAllBytes(path);
            }
        }
        ZipFile zip = archive != null && archive.getEntry(key) != null ? archive : vanilla;
        ZipEntry entry = zip.getEntry(key);
        if (entry == null) return null;
        try (var in = zip.getInputStream(entry)) {
            return in.readAllBytes();
        }
    }

    public JsonObject json(String kind, String name) throws IOException {
        String key = kind + "/" + id(name);
        if (!cache.containsKey(key)) {
            byte[] data = read(kind, name, ".json");
            try {
                cache.put(
                        key,
                        data == null
                                ? null
                                : JsonParser.parseString(new String(data, UTF_8))
                                        .getAsJsonObject());
            } catch (RuntimeException e) {
                throw new IOException("Invalid JSON in " + key + ": " + e.getMessage(), e);
            }
        }
        return cache.get(key);
    }

    @Override
    public void close() throws IOException {
        try {
            if (archive != null) archive.close();
        } finally {
            vanilla.close();
        }
    }
}
