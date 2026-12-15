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
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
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

    record Item(Path path, String url, String sha1, long size, Path legacy) {
        Item {
            if (!url.startsWith("https://"))
                throw new IllegalArgumentException("Refusing non-HTTPS URL " + url);
            if (!sha1.matches("[0-9a-f]{40}")) {
                throw new IllegalArgumentException("Bad SHA-1 for " + url);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        Path local = Path.of(args[0]).toAbsolutePath().normalize();
        Path cache = minecraftHome();
        Files.createDirectories(local);
        try (var channel =
                        FileChannel.open(
                                local.resolve(".lock"),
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
            List<Item> installed = install(cache, local, http, pins);
            String classpath = installed.stream().map(i -> i.path().toString())
                    .collect(Collectors.joining(File.pathSeparator));
            Path output = Path.of(args[2]);
            Files.createDirectories(output.getParent());
            Files.writeString(output, classpath);
            Files.writeString(output.resolveSibling("minecraft-home.txt"), System.getenv().getOrDefault("MINECRAFT_HOME", ""));
        }
    }

    static Path minecraftHome() {
        String override = System.getenv("MINECRAFT_HOME");
        Path home = Path.of(System.getProperty("user.home"));
        Path base = override != null && !override.isEmpty() ? Path.of(override) :
                switch (os(System.getProperty("os.name"))) {
                    case "osx" -> home.resolve("Library/Application Support/minecraft");
                    case "windows" -> Path.of(System.getenv("APPDATA"), ".minecraft");
                    default -> home.resolve(".minecraft");
                };
        if (!base.isAbsolute() || base.toString().contains(File.pathSeparator))
            throw new IllegalArgumentException("MINECRAFT_HOME must be an absolute path without " + File.pathSeparator);
        return base.normalize();
    }

    static Path libraryPath(Path cache, String relative) throws IOException {
        Path libraries = cache.resolve("libraries");
        Path file = libraries.resolve(relative).normalize();
        if (Path.of(relative).isAbsolute() || !file.startsWith(libraries) || file.equals(libraries))
            throw new IOException("Invalid library path " + relative);
        return file;
    }

    private static List<Item> install(Path cache, Path local, HttpClient http, Properties pins) throws Exception {
        String id = pins.getProperty("minecraft.version");
        String hash = pins.getProperty("minecraft.sha1");
        if (id == null || !id.matches("[0-9]+([.][0-9]+)+")) throw new IOException("Invalid minecraft.version");
        String url = "https://piston-meta.mojang.com/v1/packages/" + hash + "/" + id + ".json";
        Path dir = cache.resolve("versions").resolve(id);
        var manifest = new Item(dir.resolve(id + ".json"), url, hash, -1, local.resolve(id + ".json"));
        try {
            fetch(http, manifest);
        } catch (FileAlreadyExistsException conflict) {
            // The launcher may have a different revision of the same release metadata.
            manifest = new Item(local.resolve("metadata").resolve(hash + ".json"), url, hash, -1, manifest.legacy());
            fetch(http, manifest);
        }
        var version = readJson(manifest.path());
        if (!id.equals(version.get("id").getAsString())
                || !pins.getProperty("java.version").equals(version.getAsJsonObject("javaVersion").get("majorVersion").getAsString()))
            throw new IOException("Minecraft version metadata disagrees with minecraft.properties");
        String os = os(System.getProperty("os.name"));
        String arch = arch(System.getProperty("os.arch"));
        var wanted = new ArrayList<Item>();
        wanted.add(
                item(
                        dir.resolve(id + ".jar"), local.resolve("client.jar"),
                        version.getAsJsonObject("downloads").getAsJsonObject("client")));
        for (JsonElement element : version.getAsJsonArray("libraries")) {
            JsonObject library = element.getAsJsonObject();
            String name = library.get("name").getAsString();
            if (!allowed(library.getAsJsonArray("rules"), os, arch) || !nativeMatches(name, arch))
                continue;
            JsonObject artifact = library.getAsJsonObject("downloads").getAsJsonObject("artifact");
            Path file = libraryPath(cache, artifact.get("path").getAsString());
            wanted.add(item(file, local.resolve("libraries").resolve(file.getFileName()), artifact));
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

    private static Item item(Path path, Path legacy, JsonObject download) {
        return new Item(
                path,
                download.get("url").getAsString(),
                download.get("sha1").getAsString(),
                download.get("size").getAsLong(), legacy);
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

    static void verify(Item item) throws Exception {
        if (!Files.isRegularFile(item.path()) || !matches(item.path(), item)) {
            throw new FileAlreadyExistsException(item.path().toString(), null,
                    "File differs from the pinned release. Left untouched. Set MINECRAFT_HOME to use another directory.");
        }
    }

    // Link a verified sibling into place. Even an atomic rename can overwrite a
    // file created by another tool or launcher since the initial lookup.
    static void publish(Path part, Item item) throws Exception {
        try {
            Files.createLink(item.path(), part);
        } catch (FileAlreadyExistsException raced) {
            verify(item);
        }
    }

    static void fetch(HttpClient http, Item item) throws Exception {
        if (Files.exists(item.path(), LinkOption.NOFOLLOW_LINKS)) {
            verify(item);
            return;
        }
        Files.createDirectories(item.path().getParent());
        Path part = Files.createTempFile(item.path().getParent(), ".mcpreview-", ".part");
        try {
            if (item.legacy() != null && Files.isRegularFile(item.legacy())) {
                try (var in = Files.newInputStream(item.legacy());
                     var out = Files.newOutputStream(part)) {
                    in.transferTo(out);
                }
                if (matches(part, item)) {
                    publish(part, item);
                    return;
                }
            }
            for (int attempt = 1; ; attempt++) {
                try {
                    download(http, item, part);
                    if (!matches(part, item)) throw new IOException("Hash or size mismatch for " + item.url());
                    break;
                } catch (IOException e) {
                    if (attempt == ATTEMPTS)
                        throw new IOException("Could not download " + item.url(), e);
                    Thread.sleep(500L << attempt);
                }
            }
            publish(part, item);
        } finally {
            Files.deleteIfExists(part);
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
