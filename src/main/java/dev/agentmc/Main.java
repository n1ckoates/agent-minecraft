package dev.agentmc;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;

import java.io.*;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Collectors;

public final class Main {
    static final String HELP =
            """
            agent-minecraft [--session NAME] COMMAND
              install                              fetch Minecraft 26.4 and Fabric
              launch [--foreground] [--player NAME] open a dedicated local client
              connect 127.0.0.1[:PORT]             join a trusted offline server, accept its packs
              snapshot                             inspect player, entities, effects, chat and HUD
              wait menu | wait ready | wait ticks N wait for startup, play or 1–400 ticks
              wait item ID                         match a hotbar item or item model
              wait chat TEXT | wait effect ID      match recent chat or a rendered post effect
              wait world ID | wait screen NAME     match dimension or GUI class
              command 'example args'               send a server command
              look YAW PITCH | slot 1-9            aim in degrees or select a hotbar slot
              move forward|back|left|right|jump N  press for 1–400 ticks
              use [--capture FILE.png --ticks N]   right-click, optionally capture after N ticks
              attack                               left-click once
              screenshot FILE.png                  save the actual game framebuffer
              close                                quit this client
            Default session is "default". Actions use the foreground game state of that session.
            """;
    private static final Path ROOT =
            Path.of(System.getProperty("agent.root", ".")).toAbsolutePath().normalize();
    private Process launched;
    private final Path session, socket, log;

    Main(String name) {
        check(name.matches("[A-Za-z0-9_-]{1,24}"), "Invalid session name");
        session = ROOT.resolve(".sessions").resolve(name);
        socket = session.resolve("control.sock");
        log = session.resolve("client.log");
    }

    public static void main(String[] args) {
        try {
            List<String> a = new ArrayList<>(List.of(args));
            String name = "default";
            if (!a.isEmpty() && a.getFirst().equals("--session")) {
                check(a.size() >= 3, "Expected --session NAME COMMAND");
                a.removeFirst();
                name = a.removeFirst();
            }
            if (a.isEmpty() || List.of("-h", "--help", "help").contains(a.getFirst())) {
                System.out.print(HELP);
                return;
            }
            boolean foreground =
                    a.getFirst().equals("launch")
                            && a.size() > 1
                            && a.get(1).equals("--foreground");
            if (foreground) a.remove(1);
            Main cli = new Main(name);
            JsonObject result = cli.run(a);
            System.out.println(result);
            if (foreground) {
                Process client = cli.launched;
                var hook = new Thread(client::destroy);
                Runtime.getRuntime().addShutdownHook(hook);
                try {
                    if (client.waitFor() != 0)
                        throw new IOException("Client exited abnormally. See " + cli.log);
                } finally {
                    Runtime.getRuntime().removeShutdownHook(hook);
                }
            }
        } catch (Exception e) {
            JsonObject err = new JsonObject();
            err.addProperty("error", Objects.toString(e.getMessage(), e.toString()));
            System.err.println(err);
            System.exit(1);
        }
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new IllegalArgumentException(why);
    }

    static int port(String address) {
        check(
                address.matches("(localhost|127[.]0[.]0[.]1)(:[0-9]{1,5})?"),
                "Expected 127.0.0.1[:PORT] or localhost[:PORT]");
        int p = address.contains(":") ? Integer.parseInt(address.split(":")[1]) : 25565;
        check(p > 0 && p <= 65535, "Invalid port");
        return p;
    }

    private JsonObject run(List<String> a) throws Exception {
        String op = a.getFirst();
        int n = a.size();
        switch (op) {
            case "install" -> {
                check(n == 1, HELP);
                RuntimeFiles.install(ROOT.resolve(".runtime"));
                return ok();
            }
            case "launch" -> {
                check(n == 1 || n == 3 && a.get(1).equals("--player"), HELP);
                return launch(n == 1 ? "AgentMC" : a.get(2));
            }
            case "connect" -> {
                check(n == 2, HELP);
                request(List.of(op, "" + port(a.get(1))));
                return await("ready", "");
            }
            case "wait" -> {
                check(
                        n == 2 && List.of("ready", "menu").contains(a.get(1))
                                || n == 3
                                        && List.of(
                                                        "item", "world", "screen", "effect", "chat",
                                                        "ticks")
                                                .contains(a.get(1)),
                        HELP);
                if (!a.get(1).equals("ticks")) return await(a.get(1), n == 2 ? "" : a.get(2));
            }
            case "command" -> {
                check(n >= 2, HELP);
                String command = String.join(" ", a.subList(1, n)).replaceFirst("^/", "");
                check(
                        !command.isBlank()
                                && command.length() <= 256
                                && command.chars().noneMatch(Character::isISOControl),
                        "Invalid command");
                return request(List.of(op, command));
            }
            case "use", "screenshot" -> {
                if (op.equals("use") && n == 1) return request(a);
                boolean timed = op.equals("use");
                check(
                        timed
                                ? n == 5
                                        && a.get(1).equals("--capture")
                                        && a.get(3).equals("--ticks")
                                : n == 2,
                        HELP);
                Path destination = Path.of(a.get(timed ? 2 : 1)).toAbsolutePath().normalize();
                check(destination.toString().endsWith(".png"), "Expected a .png file");
                Files.createDirectories(destination.getParent());
                JsonObject result = request(timed ? List.of(op, a.get(4)) : List.of(op));
                String file = result.remove("file").getAsString();
                check(file.matches("frame-[0-9]+[.]png"), "Unexpected screenshot path");
                Files.move(session.resolve(file), destination, StandardCopyOption.REPLACE_EXISTING);
                result.addProperty("path", destination.toString());
                return result;
            }
            case "look", "move" -> check(n == 3, HELP);
            case "slot" -> check(n == 2, HELP);
            case "snapshot", "attack" -> check(n == 1, HELP);
            case "close" -> {
                check(n == 1, HELP);
                var pid = process();
                var result = request(a);
                if (pid.isPresent()) pid.get().onExit().get(20, TimeUnit.SECONDS);
                return result;
            }
            default -> throw new IllegalArgumentException(HELP);
        }
        return request(a);
    }

    static boolean matches(JsonObject state, String kind, String value) {
        return switch (kind) {
            case "ready", "menu" -> state.get(kind).getAsBoolean();
            case "item" ->
                    state.getAsJsonArray("hotbar").asList().stream()
                            .map(JsonElement::getAsJsonObject)
                            .anyMatch(
                                    i ->
                                            List.of("model", "item").stream()
                                                    .anyMatch(
                                                            k ->
                                                                    i.has(k)
                                                                            && i.get(k)
                                                                                    .getAsString()
                                                                                    .equals(
                                                                                            value)));
            case "chat", "effect" ->
                    state.getAsJsonArray(kind.equals("chat") ? "chat" : "effects").asList().stream()
                            .anyMatch(
                                    x ->
                                            kind.equals("chat")
                                                    ? x.getAsString().contains(value)
                                                    : x.getAsString().equals(value));
            default ->
                    state.has(kind)
                            && !state.get(kind).isJsonNull()
                            && state.get(kind).getAsString().equals(value);
        };
    }

    private JsonObject await(String kind, String value) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        JsonObject s = null;
        do {
            if (kind.equals("menu") && (!Files.exists(socket) || process().isEmpty())) {
                Thread.sleep(150);
                continue;
            }
            s = request(List.of("snapshot"));
            if (matches(s, kind, value)) return s;
            if (kind.equals("ready") && s.get("screen").toString().contains("DisconnectedScreen"))
                break;
            Thread.sleep(125);
        } while (System.nanoTime() < end);
        if (s == null) throw new IOException("No client started. See " + log);
        throw new IOException(
                "Didn't reach "
                        + kind
                        + " "
                        + value
                        + " (screen="
                        + s.get("screen")
                        + ", world="
                        + s.get("world")
                        + "). See "
                        + log);
    }

    private Optional<ProcessHandle> process() throws IOException {
        Path pid = session.resolve("pid");
        if (!Files.exists(pid)) return Optional.empty();
        String[] fields = Files.readString(pid).trim().split(" ");
        if (fields.length != 2) return Optional.empty();
        return ProcessHandle.of(Long.parseLong(fields[0]))
                .filter(ProcessHandle::isAlive)
                .filter(
                        p ->
                                p.info()
                                        .startInstant()
                                        .map(i -> i.toString().equals(fields[1]))
                                        .orElse(false));
    }

    private JsonObject launch(String player) throws Exception {
        check(player.matches("[a-zA-Z0-9_]{1,16}"), "Invalid player name");
        check(
                socket.toString().getBytes(UTF_8).length < 104,
                "Checkout path too long for Unix socket. Use a shorter path or session name.");
        var perms =
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"));
        Files.createDirectories(session, perms);
        Files.setPosixFilePermissions(session, perms.value());
        try (var channel =
                        FileChannel.open(
                                session.resolve("launch.lock"),
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                var lock = channel.tryLock()) {
            check(
                    lock != null && process().isEmpty(),
                    "Session already running. Try snapshot or choose another --session.");
            Files.deleteIfExists(socket);
            var runtime = RuntimeFiles.install(ROOT.resolve(".runtime"));
            Path game = session.resolve("game");
            Files.createDirectories(game.resolve("mods"));
            Files.copy(
                    ROOT.resolve("build/install/agent-minecraft/mod/agent-minecraft-mod.jar"),
                    game.resolve("mods/agent-minecraft.jar"),
                    StandardCopyOption.REPLACE_EXISTING);
            if (!Files.exists(game.resolve("options.txt")))
                Files.writeString(
                        game.resolve("options.txt"),
                        """
                        onboardAccessibility:false
                        tutorialStep:none
                        pauseOnLostFocus:false
                        soundCategory_master:0.0
                        gamma:0.0
                        renderDistance:7
                        simulationDistance:5
                        maxFps:60
                        guiScale:2
                        """);
            String uuid =
                    UUID.nameUUIDFromBytes(("OfflinePlayer:" + player).getBytes(UTF_8)).toString();
            var args =
                    new ArrayList<>(
                            List.of(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-Xmx2500M",
                                    "-Dagent.socket=" + socket));
            args.addAll(runtime.jvmArgs());
            args.addAll(
                    List.of(
                            "-cp",
                            runtime.classpath().stream()
                                    .map(Path::toString)
                                    .collect(Collectors.joining(File.pathSeparator)),
                            RuntimeFiles.MAIN_CLASS,
                            "--offlineDeveloperMode",
                            "--username",
                            player,
                            "--uuid",
                            uuid,
                            "--accessToken",
                            "0",
                            "--version",
                            RuntimeFiles.MINECRAFT_VERSION,
                            "--versionType",
                            "release",
                            "--gameDir",
                            game.toString(),
                            "--assetsDir",
                            runtime.assets().toString(),
                            "--assetIndex",
                            runtime.assetIndex(),
                            "--width",
                            "960",
                            "--height",
                            "540"));
            Process p =
                    new ProcessBuilder(args)
                            .directory(game.toFile())
                            .redirectInput(new File("/dev/null"))
                            .redirectErrorStream(true)
                            .redirectOutput(log.toFile())
                            .start();
            launched = p;
            Files.writeString(
                    session.resolve("pid"), p.pid() + " " + p.info().startInstant().orElseThrow());
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(100);
            try {
                while (p.isAlive() && System.nanoTime() < end) {
                    if (Files.exists(socket)) {
                        JsonObject state = request(List.of("snapshot"));
                        if (state.get("menu").getAsBoolean()) {
                            state.addProperty("pid", p.pid());
                            return state;
                        }
                    }
                    Thread.sleep(200);
                }
            } catch (Exception e) {
                p.destroy();
                throw e;
            }
            if (p.isAlive()) p.destroy();
            throw new IOException("Client failed to reach title screen. See " + log);
        }
    }

    private JsonObject request(List<String> args) throws Exception {
        if (!Files.exists(socket) || process().isEmpty())
            throw new IOException("Session is offline. Run launch first. Log: " + log);
        try (var ch = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
            var writer = Channels.newWriter(ch, UTF_8);
            writer.write(new Gson().toJson(args) + "\n");
            writer.flush();
            var line =
                    new FutureTask<>(
                            () -> new BufferedReader(Channels.newReader(ch, UTF_8)).readLine());
            Thread.startVirtualThread(line);
            String raw = line.get(35, TimeUnit.SECONDS);
            if (raw == null) throw new IOException("Client closed the connection. See " + log);
            JsonObject response = JsonParser.parseString(raw).getAsJsonObject();
            if (response.has("error")) throw new IOException(response.get("error").getAsString());
            return response;
        }
    }

    private static JsonObject ok() {
        var o = new JsonObject();
        o.addProperty("ok", true);
        return o;
    }
}
