package com.nickoates.agentminecraft;

import com.google.gson.*;
import java.util.*;

/**
 * Control requests from the CLI. The CLI checks its own syntax and sends typed requests. Values are
 * checked against game rules here, and game state later on the game thread.
 */
public final class Protocol {
    /** The typed request version. Requests carry it as {@code v}. */
    public static final int VERSION = 3;

    private Protocol() {}

    public sealed interface Command {}

    public record Snapshot() implements Command {}

    public record Close() implements Command {}

    public record Connect(int port) implements Command {}

    public record Reconnect() implements Command {}

    public record Disconnect() implements Command {}

    public record StartRecording(String path, int fps, boolean contactSheet) implements Command {}

    public record StopRecording() implements Command {}

    public record Screenshot() implements Command {}

    /** {@code since} is -1 for the whole history. */
    public record Events(long since, boolean clear) implements Command {}

    /** Details of the block at integer coordinates. */
    public record InspectBlock(int x, int y, int z) implements Command {}

    /** Details behind a ref such as {@code @e1}, {@code @b1}, {@code @w1} or {@code @s1}. */
    public record InspectRef(String ref) implements Command {}

    public record WaitTicks(int ticks) implements Command {}

    /** A state condition: ready, menu, pack, item, world, screen, entity or effect. */
    public record WaitFor(String condition, String value, boolean gone) implements Command {}

    public record WaitBlock(int x, int y, int z, String id) implements Command {}

    public record WaitPosition(double x, double y, double z, double radius) implements Command {}

    /**
     * A chat or sound event. {@code since} wins over {@code fresh}, which means since the request
     * started. Without either, chat matches the visible history and sound the whole log.
     */
    public record WaitEvent(String kind, String text, Long since, boolean fresh)
            implements Command {}

    public record KeyDown(String key) implements Command {}

    public record KeyUp(String key) implements Command {}

    public record Move(String key, int ticks) implements Command {}

    public record Press(String key) implements Command {}

    public record Type(String text) implements Command {}

    public record Mouse(List<String> args) implements Command {}

    public record ServerCommand(String text) implements Command {}

    public record Look(float yaw, float pitch) implements Command {}

    public record LookAt(double x, double y, double z) implements Command {}

    public record LookAtEntity(String id) implements Command {}

    public record Slot(int slot) implements Command {}

    public record Use() implements Command {}

    public record Attack() implements Command {}

    public record ListOptions() implements Command {}

    /** The client checks names and values against its own options. */
    public record SetOption(String name, String value) implements Command {}

    public record Batch(boolean bail, List<Command> steps) implements Command {}

    /** A batch step that failed validation. It fails when reached, like any other step. */
    public record Invalid(RuntimeException error) implements Command {}

    /** Reads one typed request line. */
    public static Command parse(String line) {
        JsonObject o = object(JsonParser.parseString(line));
        int version = o.has("v") ? o.get("v").getAsInt() : 0;
        if (version != VERSION)
            throw new IllegalArgumentException("Unsupported protocol version " + version);
        return decode(o);
    }

    private static JsonObject object(JsonElement e) {
        if (!e.isJsonObject()) throw new IllegalArgumentException("Expected a typed request");
        return e.getAsJsonObject();
    }

    private static final String LOOK_AT = "Expected look-at X Y Z or look-at entity ID";

    static Command decode(JsonObject o) {
        String op = text(o, "op");
        return switch (op) {
            case "snapshot" -> new Snapshot();
            case "close" -> new Close();
            case "connect" -> new Connect(range(text(o, "port"), 65535));
            case "reconnect" -> new Reconnect();
            case "disconnect" -> new Disconnect();
            case "screenshot" -> new Screenshot();
            case "record" ->
                    switch (text(o, "action")) {
                        case "start" ->
                                new StartRecording(
                                        text(o, "path"),
                                        range(text(o, "fps"), 60),
                                        flag(o, "contactSheet"));
                        case "stop" -> new StopRecording();
                        default ->
                                throw new IllegalArgumentException("Expected record start or stop");
                    };
            case "events" ->
                    new Events(o.has("since") ? cursor(text(o, "since")) : -1, flag(o, "clear"));
            case "inspect" -> {
                if (!o.has("ref")) {
                    int[] p = blockPosition(o);
                    yield new InspectBlock(p[0], p[1], p[2]);
                }
                String ref = text(o, "ref");
                if (!ref.matches("@[ebws][1-9][0-9]{0,8}"))
                    throw new IllegalArgumentException(
                            "Expected a ref such as @e1, @b1, @w1 or @s1: " + ref);
                yield new InspectRef(ref);
            }
            case "wait" -> waitFor(o);
            case "keydown" -> new KeyDown(text(o, "key"));
            case "keyup" -> new KeyUp(text(o, "key"));
            case "move" -> new Move(text(o, "key"), range(text(o, "ticks"), 400));
            case "press" -> new Press(text(o, "key"));
            case "type" -> new Type(text(o, "text"));
            case "mouse" -> {
                List<String> args = new ArrayList<>();
                if (o.has("args"))
                    for (JsonElement e : o.getAsJsonArray("args")) args.add(e.getAsString());
                yield new Mouse(List.copyOf(args));
            }
            case "command" -> new ServerCommand(text(o, "text"));
            case "look" -> {
                float yaw = Float.parseFloat(text(o, "yaw")),
                        pitch = Float.parseFloat(text(o, "pitch"));
                if (!Float.isFinite(yaw) || !Float.isFinite(pitch) || Math.abs(pitch) > 90)
                    throw new IllegalArgumentException("Expected finite yaw and pitch in [-90,90]");
                yield new Look(yaw, pitch);
            }
            case "look-at" -> {
                if (o.has("entity")) yield new LookAtEntity(text(o, "entity"));
                JsonArray at = o.getAsJsonArray("at");
                if (at == null || at.size() != 3) throw new IllegalArgumentException(LOOK_AT);
                yield new LookAt(
                        coordinate(at.get(0).getAsString()),
                        coordinate(at.get(1).getAsString()),
                        coordinate(at.get(2).getAsString()));
            }
            case "slot" -> new Slot(range(text(o, "slot"), 9));
            case "use" -> new Use();
            case "attack" -> new Attack();
            case "options" -> {
                if (!o.has("name") && !o.has("value")) yield new ListOptions();
                String name = text(o, "name"), value = text(o, "value");
                if (name.isEmpty() || value.isEmpty())
                    throw new IllegalArgumentException("Expected options or options NAME VALUE");
                yield new SetOption(name, value);
            }
            case "batch" -> {
                List<Command> steps = new ArrayList<>();
                for (JsonElement e : o.getAsJsonArray("steps")) steps.add(step(e));
                yield new Batch(flag(o, "bail"), List.copyOf(steps));
            }
            default -> throw new IllegalArgumentException("Unknown action");
        };
    }

    /** Batches report each invalid step in place, so earlier steps still run. */
    private static Command step(JsonElement e) {
        try {
            JsonObject o = object(e);
            if (text(o, "op").equals("batch")) throw new IllegalArgumentException("Unknown action");
            return decode(o);
        } catch (RuntimeException error) {
            return new Invalid(error);
        }
    }

    private static Command waitFor(JsonObject o) {
        String kind = text(o, "condition");
        return switch (kind) {
            case "ticks" -> new WaitTicks(range(text(o, "ticks"), 400));
            case "block" -> {
                int[] p = blockPosition(o);
                yield new WaitBlock(p[0], p[1], p[2], text(o, "value"));
            }
            case "position" -> {
                JsonArray at = o.getAsJsonArray("at");
                double x = finite(at.get(0).getAsString()),
                        y = finite(at.get(1).getAsString()),
                        z = finite(at.get(2).getAsString());
                double r = o.has("radius") ? finite(text(o, "radius")) : 0.5;
                if (r < 0) throw new IllegalArgumentException("Negative radius");
                yield new WaitPosition(x, y, z, r);
            }
            case "chat", "sound" ->
                    new WaitEvent(
                            kind,
                            text(o, "value"),
                            o.has("since") ? cursor(text(o, "since")) : null,
                            flag(o, "new"));
            case "ready", "menu", "pack", "item", "world", "screen", "entity", "effect" ->
                    new WaitFor(kind, text(o, "value"), flag(o, "gone"));
            default -> throw new IllegalArgumentException("Unknown wait condition: " + kind);
        };
    }

    /** Roughly the CLI form of a command, for error messages. */
    public static String describe(Command command) {
        return switch (command) {
            case Snapshot c -> "snapshot";
            case Close c -> "close";
            case Connect c -> "connect " + c.port();
            case Reconnect c -> "reconnect";
            case Disconnect c -> "disconnect";
            case StartRecording c -> "record start " + c.path();
            case StopRecording c -> "record stop";
            case Screenshot c -> "screenshot";
            case Events c -> "events";
            case InspectBlock c -> words("inspect", c.x(), c.y(), c.z());
            case InspectRef c -> words("inspect", c.ref());
            case WaitTicks c -> words("wait ticks", c.ticks());
            case WaitFor c -> words("wait", c.condition(), c.value(), c.gone() ? "--gone" : "");
            case WaitBlock c -> words("wait block", c.x(), c.y(), c.z(), c.id());
            case WaitPosition c ->
                    words("wait position", c.x(), c.y(), c.z(), "--radius", c.radius());
            case WaitEvent c ->
                    words(
                            "wait",
                            c.kind(),
                            c.text(),
                            c.since() != null ? "--since " + c.since() : c.fresh() ? "--new" : "");
            case KeyDown c -> words("keydown", c.key());
            case KeyUp c -> words("keyup", c.key());
            case Move c -> words("move", c.key(), c.ticks());
            case Press c -> words("press", c.key());
            case Type c -> words("type", c.text());
            case Mouse c -> words("mouse", String.join(" ", c.args()));
            case ServerCommand c -> words("command", c.text());
            case Look c -> words("look", c.yaw(), c.pitch());
            case LookAt c -> words("look-at", c.x(), c.y(), c.z());
            case LookAtEntity c -> words("look-at entity", c.id());
            case Slot c -> words("slot", c.slot());
            case Use c -> "use";
            case Attack c -> "attack";
            case ListOptions c -> "options";
            case SetOption c -> words("options", c.name(), c.value());
            case Batch c -> "batch";
            case Invalid c -> c.error().toString();
        };
    }

    private static String words(Object... parts) {
        StringJoiner out = new StringJoiner(" ");
        for (Object part : parts) if (!part.toString().isEmpty()) out.add(part.toString());
        return out.toString();
    }

    /** The CLI omits empty text, so a missing field reads as empty. */
    private static String text(JsonObject o, String name) {
        JsonElement e = o.get(name);
        if (e == null || e.isJsonNull()) return "";
        if (!e.isJsonPrimitive()) throw new IllegalArgumentException("Expected text for " + name);
        return e.getAsString();
    }

    private static boolean flag(JsonObject o, String name) {
        return o.has(name) && o.get(name).getAsBoolean();
    }

    private static int[] blockPosition(JsonObject o) {
        JsonArray at = o.getAsJsonArray("at");
        if (at == null || at.size() != 3) throw new IllegalArgumentException("Expected X Y Z");
        return new int[] {
            Integer.parseInt(at.get(0).getAsString()),
            Integer.parseInt(at.get(1).getAsString()),
            Integer.parseInt(at.get(2).getAsString())
        };
    }

    static int range(String s, int max) {
        int n = Integer.parseInt(s);
        if (n < 1 || n > max) throw new IllegalArgumentException("Expected 1 to " + max);
        return n;
    }

    private static double finite(String text) {
        double n = Double.parseDouble(text);
        if (!Double.isFinite(n)) throw new IllegalArgumentException("Expected a finite number");
        return n;
    }

    private static double coordinate(String value) {
        try {
            double parsed = Double.parseDouble(value);
            if (Double.isFinite(parsed)) return parsed;
        } catch (NumberFormatException ignored) {
            // Fall through to the usage error.
        }
        throw new IllegalArgumentException(LOOK_AT);
    }

    private static long cursor(String text) {
        long n = Long.parseLong(text);
        if (n < 0) throw new IllegalArgumentException("Negative event cursor");
        return n;
    }
}
