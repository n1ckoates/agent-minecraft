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
              launch [--foreground] [--headed] [--player NAME]
                                                   default to a hidden client window
              connect 127.0.0.1[:PORT]             join a trusted offline server, accept its packs
              snapshot                             inspect player, entities, effects, chat and HUD
              wait menu | wait ready | wait ticks N wait for startup, play or 1–400 ticks
              wait item ID                         match a hotbar item or item model
              wait chat TEXT | wait effect ID      match recent chat or a rendered post effect
              wait world ID | wait screen NAME     match dimension or GUI class
              batch [--bail] "cmd" ...           in-client steps, or JSON arrays via stdin
              keydown KEY | keyup KEY              hold/release forward, back, left, right,
                                                   jump, sprint, sneak, use, attack (keyup all)
              command 'example args'               send a server command
              look YAW PITCH | slot 1-9            aim in degrees or select a hotbar slot
              move forward|back|left|right|jump N  press for 1–400 ticks
              use [--capture FILE.png --ticks N]   right-click, optionally capture after N ticks
              attack                               left-click once
              record start FILE.mp4|FILE.webm [--fps 1-60] [--contact-sheet]
              record stop                          finalize video and optional PNG summary
              screenshot FILE.png                  save the actual game framebuffer
              close                                quit this client
            Default session is "default". --foreground keeps the launcher process running.
            """;
    private static final Path ROOT =
            Path.of(System.getProperty("agent.root", ".")).toAbsolutePath().normalize();
    private Process foregroundClient;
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
            Main cli = new Main(name);
            JsonObject result = cli.run(a);
            if (result.has("results")) {
                System.out.println(result.get("results"));
                if (!result.get("ok").getAsBoolean()) System.exit(1);
                return;
            }
            System.out.println(result);
            if (cli.foregroundClient != null) {
                Process client = cli.foregroundClient;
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
                return launch(Launch.parse(a));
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
            case "record" -> {
                String binary = Recording.ffmpeg(ROOT);
                if (n == 2 && a.get(1).equals("stop")) {
                    var result = request(a);
                    Recording.finish(result, session, binary);
                    return result;
                }
                return request(Recording.parse(a).start(binary));
            }
            case "batch" -> {
                Batch batch = Batch.parse(a.subList(1, n), System.in);
                JsonObject reply = request(batch.wire());
                batch.publish(reply, session);
                return reply;
            }
            case "snapshot" -> check(n == 1, HELP);
            case "close" -> {
                check(n == 1, HELP);
                var pid = process();
                var result = request(a);
                if (pid.isPresent()) pid.get().onExit().get(20, TimeUnit.SECONDS);
                return result;
            }
            default -> {
                Batch.Step step = Batch.step(a);
                JsonObject result = request(step.args());
                step.publish(result, session);
                return result;
            }
        }
        return request(a);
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
            if (Condition.matches(s, kind, value)) return s;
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

    record Launch(String player, boolean foreground, boolean headed) {
        static Launch parse(List<String> args) {
            String player = null;
            boolean foreground = false, headed = false;
            for (int i = 1; i < args.size(); i++) {
                switch (args.get(i)) {
                    case "--foreground" -> foreground = true;
                    case "--headed" -> headed = true;
                    case "--player" -> {
                        check(player == null && i + 1 < args.size(), HELP);
                        player = args.get(++i);
                        check(player.matches("[a-zA-Z0-9_]{1,16}"), "Invalid player name");
                    }
                    default -> throw new IllegalArgumentException(HELP);
                }
            }
            return new Launch(player == null ? "AgentMC" : player, foreground, headed);
        }
    }

    private JsonObject launch(Launch options) throws Exception {
        String player = options.player();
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
                                    "-Dagent.ffmpeg=" + Recording.ffmpeg(ROOT),
                                    "-Dagent.socket=" + socket));
            if (!options.headed()) {
                args.add("-Dagent.hidden=true");
                args.add("-Dapple.awt.UIElement=true");
            }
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
            var builder = new ProcessBuilder(args);
            if (!options.headed()) {
                // Keep SDL from activating the client app on macOS before the first render.
                builder.environment().put("SDL_MAC_BACKGROUND_APP", "1");
                builder.environment().put("SDL_WINDOW_ACTIVATE_WHEN_SHOWN", "0");
            }
            Process p =
                    builder.directory(game.toFile())
                            .redirectInput(new File("/dev/null"))
                            .redirectErrorStream(true)
                            .redirectOutput(log.toFile())
                            .start();
            if (options.foreground()) foregroundClient = p;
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
            String raw = line.get(args.getFirst().equals("batch") ? 140 : 40, TimeUnit.SECONDS);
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
