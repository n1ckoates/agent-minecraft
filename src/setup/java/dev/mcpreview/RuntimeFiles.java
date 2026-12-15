package dev.mcpreview;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.File;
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
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Collectors;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Fetch only the release client and its libraries. Never start it or install game assets. */
public final class RuntimeFiles {
    private static final long MAX_METADATA = 8L << 20;
    private static final int PARALLEL = 24;
    private static final int ATTEMPTS = 4;
    private static final Duration TRANSFER_TIMEOUT = Duration.ofMinutes(5);

    record Item(Path path, String url, String sha1, long size) {
        Item {
            if (!url.startsWith("https://"))
                throw new IllegalArgumentException("Refusing non-HTTPS URL " + url);
            if (!sha1.matches("[0-9a-f]{40}")) {
                throw new IllegalArgumentException("Bad SHA-1 for " + url);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path cache = Path.of(args[0]);
        cache = cache.toAbsolutePath().normalize();
        Files.createDirectories(cache);
        try (var channel =
                        FileChannel.open(
                                cache.resolve(".lock"),
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                var lock = channel.lock();
                var http =
                        HttpClient.newBuilder()
                                .connectTimeout(Duration.ofSeconds(15))
                                .followRedirects(HttpClient.Redirect.NORMAL)
                                .build()) {
            Properties pins = new Properties();
            try (var stream = Files.newInputStream(Path.of(args[1]))) {
                pins.load(stream);
            }
            List<Item> installed = install(cache, http, pins);
            String classpath = installed.stream().map(i -> i.path().toString())
                    .collect(Collectors.joining(File.pathSeparator));
            Path output = Path.of(args[2]);
            Files.createDirectories(output.getParent());
            Files.writeString(output, classpath);
        }
    }

    private static List<Item> install(Path cache, HttpClient http, Properties pins) throws Exception {
        String id = pins.getProperty("minecraft.version");
        String hash = pins.getProperty("minecraft.sha1");
        if (id == null || !id.matches("[0-9]+([.][0-9]+)+")) throw new IOException("Invalid minecraft.version");
        String url = "https://piston-meta.mojang.com/v1/packages/" + hash + "/" + id + ".json";
        var manifest = new Item(cache.resolve(id + ".json"), url, hash, -1);
        fetch(http, manifest);
        var version = readJson(manifest.path());
        if (!id.equals(version.get("id").getAsString())
                || !pins.getProperty("java.version").equals(version.getAsJsonObject("javaVersion").get("majorVersion").getAsString()))
            throw new IOException("Minecraft version metadata disagrees with minecraft.properties");
        String os = os(System.getProperty("os.name"));
        String arch = arch(System.getProperty("os.arch"));
        var wanted = new ArrayList<Item>();
        wanted.add(
                item(
                        cache.resolve("client.jar"),
                        version.getAsJsonObject("downloads").getAsJsonObject("client")));
        for (JsonElement element : version.getAsJsonArray("libraries")) {
            JsonObject library = element.getAsJsonObject();
            String name = library.get("name").getAsString();
            if (!allowed(library.getAsJsonArray("rules"), os, arch) || !nativeMatches(name, arch))
                continue;
            JsonObject artifact = library.getAsJsonObject("downloads").getAsJsonObject("artifact");
            String file = Path.of(artifact.get("path").getAsString()).getFileName().toString();
            wanted.add(item(cache.resolve("libraries").resolve(file), artifact));
        }
        if (wanted.stream().map(Item::path).distinct().count() != wanted.size())
            throw new IOException("Duplicate runtime artifact filenames in " + id);
        fetchAll(http, wanted);
        return wanted;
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
        boolean hasNatives =
                classifier.startsWith("natives-") || classifier.endsWith("x86_64") || arm;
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

    private static Item item(Path path, JsonObject download) {
        return new Item(
                path,
                download.get("url").getAsString(),
                download.get("sha1").getAsString(),
                download.get("size").getAsLong());
    }

    private static JsonObject readJson(Path path) throws IOException {
        return JsonParser.parseString(Files.readString(path)).getAsJsonObject();
    }

    private static void fetchAll(HttpClient http, Collection<Item> items) throws Exception {
        try (var pool = Executors.newFixedThreadPool(PARALLEL, Thread.ofVirtual().factory())) {
            List<Future<Void>> pending = new ArrayList<>();
            for (Item item : items) {
                pending.add(
                        pool.submit(
                                (Callable<Void>)
                                        () -> {
                                            fetch(http, item);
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

    private static void fetch(HttpClient http, Item item) throws Exception {
        if (Files.isRegularFile(item.path()) && matches(item.path(), item)) return;
        Files.createDirectories(item.path().getParent());
        // The install lock makes a fixed name safe, and reusing it leaves no litter after a crash.
        Path part = item.path().resolveSibling(item.path().getFileName() + ".part");
        for (int attempt = 1; ; attempt++) {
            try {
                download(http, item, part);
                if (!matches(part, item))
                    throw new IOException("Hash or size mismatch for " + item.url());
                try {
                    Files.move(
                            part,
                            item.path(),
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(part, item.path(), StandardCopyOption.REPLACE_EXISTING);
                }
                return;
            } catch (IOException e) {
                Files.deleteIfExists(part);
                if (attempt == ATTEMPTS)
                    throw new IOException("Could not download " + item.url(), e);
                Thread.sleep(500L << attempt);
            }
        }
    }

    private static void download(HttpClient http, Item item, Path part) throws Exception {
        long limit = item.size() >= 0 ? item.size() : MAX_METADATA;
        HttpRequest request =
                HttpRequest.newBuilder(URI.create(item.url()))
                        .timeout(Duration.ofSeconds(30))
                        .header("User-Agent", "mcpreview")
                        .build();
        HttpResponse.BodyHandler<Path> body =
                BodyHandlers.limiting(
                        BodyHandlers.ofFile(
                                part,
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE,
                                StandardOpenOption.TRUNCATE_EXISTING),
                        limit);
        HttpResponse.BodyHandler<Path> checked =
                info -> {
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

    static boolean matches(Path path, Item item) throws Exception {
        if (item.size() >= 0) {
            if (Files.size(path) != item.size()) return false;
        }
        var digest = MessageDigest.getInstance("SHA-1");
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[1 << 16];
            for (int read; (read = in.read(buffer)) >= 0; ) digest.update(buffer, 0, read);
        }
        return HexFormat.of().formatHex(digest.digest()).equals(item.sha1());
    }
}
