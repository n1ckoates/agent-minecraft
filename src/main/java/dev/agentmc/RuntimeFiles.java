package dev.agentmc;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.channels.FileChannel;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Resolves the vanilla client and Fabric Loader into a local cache. Every download is checked
 * against a published SHA-1 and size before it appears under its final name. Launch
 * {@link #MAIN_CLASS} with {@link #jvmArgs} and {@link #classpath}; the vanilla jar is on the
 * classpath, which is where Knot looks for the game.
 */
public record RuntimeFiles(List<Path> classpath, Path assets, String assetIndex, List<String> jvmArgs) {
    public static final String MINECRAFT_VERSION = "26.4";
    public static final String LOADER_VERSION = "0.20.1";
    public static final String MAIN_CLASS = "net.fabricmc.loader.impl.launch.knot.KnotClient";

    // Pinning the version JSON pins the client, libraries and assets, which it lists by hash.
    private static final String VERSION_SHA1 = "3a6156214e8e872d28b5b9e8a0ec6d668db7508c";
    private static final String VERSION_URL =
            "https://piston-meta.mojang.com/v1/packages/" + VERSION_SHA1 + "/" + MINECRAFT_VERSION + ".json";
    private static final String PROFILE_URL = "https://meta.fabricmc.net/v2/versions/loader/"
            + MINECRAFT_VERSION + "/" + LOADER_VERSION + "/profile/json";
    private static final String OBJECTS_URL = "https://resources.download.minecraft.net/";

    // The profile lists hashes for every library except the loader itself.
    private static final String LOADER_NAME = "net.fabricmc:fabric-loader:" + LOADER_VERSION;
    private static final String LOADER_SHA1 = "7c7f9831e9f27b303d5d08decb5f4258a9f03296";
    private static final long LOADER_SIZE = 1_988_880;

    private static final long MAX_METADATA = 8L << 20;
    private static final int PARALLEL = 24;
    private static final int ATTEMPTS = 4;
    private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(5);

    public RuntimeFiles {
        classpath = List.copyOf(classpath);
        jvmArgs = List.copyOf(jvmArgs);
    }

    /** A file to fetch. Size -1 means unknown; a null hash means none is published. */
    record Item(Path path, String url, String sha1, long size) {
        Item {
            if (!url.startsWith("https://")) throw new IllegalArgumentException("Refusing non-HTTPS URL " + url);
            if (sha1 != null && !sha1.matches("[0-9a-f]{40}")) {
                throw new IllegalArgumentException("Bad SHA-1 for " + url);
            }
        }
    }

    public static synchronized RuntimeFiles install(Path cache) throws Exception {
        cache = cache.toAbsolutePath().normalize();
        Files.createDirectories(cache);
        try (var channel = FileChannel.open(cache.resolve(".lock"),
                        StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                var lock = channel.lock();
                var http = HttpClient.newBuilder()
                        .connectTimeout(Duration.ofSeconds(15))
                        .followRedirects(HttpClient.Redirect.NORMAL)
                        .build()) {
            return install(cache, http);
        }
    }

    private static RuntimeFiles install(Path cache, HttpClient http) throws Exception {
        Path fabric = cache.resolve("fabric");
        Path assets = cache.resolve("assets");

        var versionItem = new Item(cache.resolve(MINECRAFT_VERSION + ".json"), VERSION_URL, VERSION_SHA1, -1);
        fetch(http, versionItem, false);
        JsonObject version = readJson(versionItem.path());

        var profileItem = new Item(
                fabric.resolve("profile-" + LOADER_VERSION + "-" + MINECRAFT_VERSION + ".json"), PROFILE_URL, null, -1);
        fetch(http, profileItem, false);
        JsonObject profile = readJson(profileItem.path());
        if (!MAIN_CLASS.equals(profile.get("mainClass").getAsString())) {
            throw new IOException("Unexpected Fabric main class " + profile.get("mainClass"));
        }

        JsonObject index = version.getAsJsonObject("assetIndex");
        String assetIndex = index.get("id").getAsString();
        Item indexItem = item(inside(assets.resolve("indexes"), assetIndex + ".json"), index);
        fetch(http, indexItem, false);

        Map<String, Item> libraries = new LinkedHashMap<>();
        String os = os(System.getProperty("os.name"));
        String arch = arch(System.getProperty("os.arch"));
        // Fabric first, so that its version wins if vanilla ever ships the same artifact.
        for (JsonElement element : profile.getAsJsonArray("libraries")) {
            Item library = fabricLibrary(fabric.resolve("libraries"), element.getAsJsonObject());
            libraries.putIfAbsent(artifactKey(element.getAsJsonObject().get("name").getAsString()), library);
        }
        for (JsonElement element : version.getAsJsonArray("libraries")) {
            JsonObject library = element.getAsJsonObject();
            String name = library.get("name").getAsString();
            if (!allowed(library.getAsJsonArray("rules"), os, arch) || !nativeMatches(name, arch)) continue;
            JsonObject artifact = library.getAsJsonObject("downloads").getAsJsonObject("artifact");
            Path path = inside(cache.resolve("libraries"), artifact.get("path").getAsString());
            libraries.putIfAbsent(artifactKey(name), item(path, artifact));
        }
        Item client = item(cache.resolve("client.jar"),
                version.getAsJsonObject("downloads").getAsJsonObject("client"));

        Map<Path, Item> wanted = new LinkedHashMap<>();
        wanted.put(client.path(), client);
        for (Item library : libraries.values()) wanted.put(library.path(), library);
        for (Item object : assetObjects(assets, readJson(indexItem.path()))) wanted.put(object.path(), object);

        // After one fully verified install, sizes are enough to spot missing or truncated files.
        Path marker = cache.resolve(".verified");
        String stamp = VERSION_SHA1 + " " + LOADER_SHA1 + " " + os + " " + arch;
        boolean verified = Files.isRegularFile(marker) && Files.readString(marker).equals(stamp);
        fetchAll(http, wanted.values(), verified);
        if (!verified) Files.writeString(marker, stamp);

        List<Path> classpath = new ArrayList<>();
        for (Item library : libraries.values()) classpath.add(library.path());
        classpath.add(client.path());

        Path natives = cache.resolve("natives");
        for (String directory : List.of("java", "jna", "lwjgl", "netty")) {
            Files.createDirectories(natives.resolve(directory));
        }
        List<String> jvmArgs = new ArrayList<>(vanillaJvmArgs(
                version.getAsJsonObject("arguments").getAsJsonArray("jvm"), natives, os, arch));
        for (JsonElement argument : profile.getAsJsonObject("arguments").getAsJsonArray("jvm")) {
            jvmArgs.add(argument.getAsString());
        }
        return new RuntimeFiles(classpath, assets, assetIndex, jvmArgs);
    }

    /** Official JVM arguments without the classpath, which callers build from {@link #classpath}. */
    static List<String> vanillaJvmArgs(JsonArray arguments, Path natives, String os, String arch) {
        List<String> result = new ArrayList<>();
        for (JsonElement element : arguments) {
            JsonElement value = element;
            if (element.isJsonObject()) {
                JsonObject conditional = element.getAsJsonObject();
                if (!allowed(conditional.getAsJsonArray("rules"), os, arch)) continue;
                value = conditional.get("value");
            }
            Iterable<JsonElement> values = value.isJsonArray() ? value.getAsJsonArray() : List.of(value);
            for (JsonElement single : values) {
                String argument = single.getAsString();
                if (argument.equals("-cp") || argument.equals("${classpath}")) continue;
                argument = argument.replace("${natives_directory}", natives.toString())
                        .replace("${launcher_name}", "agent-minecraft")
                        .replace("${launcher_version}", "1");
                if (argument.contains("${")) throw new IllegalStateException("Unknown JVM placeholder " + argument);
                result.add(argument);
            }
        }
        return result;
    }

    /** Mojang rules: denied unless the last matching rule allows. No rules means allowed. */
    static boolean allowed(JsonArray rules, String os, String arch) {
        if (rules == null) return true;
        boolean allowed = false;
        for (JsonElement element : rules) {
            JsonObject rule = element.getAsJsonObject();
            // This launcher enables no optional features such as demo mode.
            if (rule.has("features")) continue;
            JsonObject target = rule.getAsJsonObject("os");
            if (target != null) {
                if (target.has("name") && !target.get("name").getAsString().equals(os)) continue;
                if (target.has("arch") && !target.get("arch").getAsString().equals(arch)) continue;
            }
            allowed = rule.get("action").getAsString().equals("allow");
        }
        return allowed;
    }

    /** Rules only separate operating systems, so the CPU has to be read from the classifier. */
    static boolean nativeMatches(String name, String arch) {
        String[] parts = name.split(":");
        if (parts.length < 4) return true;
        String classifier = parts[3];
        boolean arm = classifier.endsWith("arm64") || classifier.endsWith("aarch_64");
        boolean hasNatives = classifier.startsWith("natives-") || classifier.endsWith("x86_64") || arm;
        return !hasNatives || arm == arch.equals("arm64");
    }

    static String os(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.contains("mac")) return "osx";
        return lower.contains("win") ? "windows" : "linux";
    }

    static String arch(String name) {
        return switch (name.toLowerCase(Locale.ROOT)) {
            case "aarch64", "arm64" -> "arm64";
            case "x86", "i386", "i686" -> "x86";
            default -> "x86_64";
        };
    }

    /** Group, artifact and classifier: what must be unique on the classpath. */
    static String artifactKey(String name) {
        String[] parts = name.split(":");
        return parts[0] + ":" + parts[1] + (parts.length > 3 ? ":" + parts[3] : "");
    }

    static String mavenPath(String name) {
        String[] parts = name.split(":");
        if (parts.length < 3 || parts.length > 4) throw new IllegalArgumentException("Bad Maven name " + name);
        String file = parts[1] + "-" + parts[2] + (parts.length == 4 ? "-" + parts[3] : "") + ".jar";
        return parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2] + "/" + file;
    }

    /** Resolves a path from metadata, refusing any that leaves the root. */
    static Path inside(Path root, String relative) {
        Path path = root.resolve(relative).normalize();
        if (!path.startsWith(root) || path.equals(root)) {
            throw new IllegalArgumentException("Path escapes " + root + ": " + relative);
        }
        return path;
    }

    private static Item fabricLibrary(Path root, JsonObject library) throws IOException {
        String name = library.get("name").getAsString();
        String relative = mavenPath(name);
        String url = library.get("url").getAsString() + relative;
        if (name.equals(LOADER_NAME)) return new Item(inside(root, relative), url, LOADER_SHA1, LOADER_SIZE);
        if (!library.has("sha1") || !library.has("size")) throw new IOException("No published hash for " + name);
        return new Item(inside(root, relative), url,
                library.get("sha1").getAsString(), library.get("size").getAsLong());
    }

    private static Item item(Path path, JsonObject download) {
        return new Item(path, download.get("url").getAsString(),
                download.get("sha1").getAsString(), download.get("size").getAsLong());
    }

    static Collection<Item> assetObjects(Path assets, JsonObject index) {
        Map<String, Item> objects = new LinkedHashMap<>();
        for (JsonElement element : index.getAsJsonObject("objects").asMap().values()) {
            JsonObject object = element.getAsJsonObject();
            String hash = object.get("hash").getAsString();
            String relative = hash.substring(0, 2) + "/" + hash;
            objects.put(hash, new Item(inside(assets.resolve("objects"), relative),
                    OBJECTS_URL + relative, hash, object.get("size").getAsLong()));
        }
        return objects.values();
    }

    private static JsonObject readJson(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    private static void fetchAll(HttpClient http, Collection<Item> items, boolean trustSize) throws Exception {
        try (var pool = Executors.newFixedThreadPool(PARALLEL, Thread.ofVirtual().factory())) {
            List<Future<Void>> pending = new ArrayList<>();
            for (Item item : items) {
                pending.add(pool.submit((Callable<Void>) () -> {
                    fetch(http, item, trustSize);
                    return null;
                }));
            }
            try {
                for (Future<Void> future : pending) future.get();
            } catch (ExecutionException e) {
                pool.shutdownNow();
                throw e.getCause() instanceof Exception cause ? cause : e;
            } catch (InterruptedException e) {
                pool.shutdownNow();
                throw e;
            }
        }
    }

    private static void fetch(HttpClient http, Item item, boolean trustSize) throws Exception {
        if (Files.isRegularFile(item.path()) && matches(item.path(), item, trustSize)) return;
        Files.createDirectories(item.path().getParent());
        // The install lock makes a fixed name safe, and reusing it leaves no litter after a crash.
        Path part = item.path().resolveSibling(item.path().getFileName() + ".part");
        for (int attempt = 1; ; attempt++) {
            try {
                download(http, item, part);
                if (!matches(part, item, false)) throw new IOException("Hash or size mismatch for " + item.url());
                try {
                    Files.move(part, item.path(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(part, item.path(), StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                Files.deleteIfExists(part);
                if (attempt == ATTEMPTS) throw new IOException("Could not download " + item.url(), e);
                Thread.sleep(500L << attempt);
            }
        }
    }

    private static void download(HttpClient http, Item item, Path part) throws Exception {
        long limit = item.size() >= 0 ? item.size() : MAX_METADATA;
        HttpRequest request = HttpRequest.newBuilder(URI.create(item.url()))
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "agent-minecraft")
                .build();
        HttpResponse.BodyHandler<Path> body = BodyHandlers.limiting(BodyHandlers.ofFile(part,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING), limit);
        HttpResponse.BodyHandler<Path> checked = info -> {
            if (info.statusCode() != 200) {
                return HttpResponse.BodySubscribers.replacing(null);
            }
            return body.apply(info);
        };
        // The request timeout may stop at the headers, so the whole transfer has its own limit.
        var response = http.sendAsync(request, checked);
        try {
            int status = response.get(TRANSFER_TIMEOUT.toSeconds(), TimeUnit.SECONDS).statusCode();
            if (status != 200) throw new IOException("HTTP " + status + " for " + item.url());
        } catch (TimeoutException e) {
            throw new IOException("Timed out downloading " + item.url(), e);
        } catch (ExecutionException e) {
            throw new IOException("Transfer failed for " + item.url(), e.getCause());
        } finally {
            response.cancel(true);
        }
    }

    static boolean matches(Path path, Item item, boolean trustSize) throws Exception {
        if (item.size() >= 0) {
            if (Files.size(path) != item.size()) return false;
            if (trustSize) return true;
        }
        if (item.sha1() == null) return parses(path);
        var digest = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[1 << 16];
            for (int read; (read = in.read(buffer)) >= 0; ) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest()).equals(item.sha1());
    }

    private static boolean parses(Path path) throws IOException {
        try {
            return readJson(path).has("libraries");
        } catch (RuntimeException e) {
            return false;
        }
    }
}
