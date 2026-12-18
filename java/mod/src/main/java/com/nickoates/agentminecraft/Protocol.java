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

    public record Screenshot(boolean annotate) implements Command {}

    /** {@code since} is -1 for the whole history. */
    public record Events(long since, boolean clear) implements Command {}

    /** Details of the block at integer coordinates. */
    public record InspectBlock(int x, int y, int z) implements Command {}

    /** Details behind a ref such as {@code @e1}, {@code @b1}, {@code @w1} or {@code @s1}. */
    public record InspectRef(String ref) implements Command {}

    public record Scan(String id, int radius, Region region) implements Command {
        public Region bounds(int x, int y, int z) {
            return region == null ? Region.around(x, y, z, radius) : region;
        }
    }

    public record WaitTicks(int ticks) implements Command {}

    /** How long a condition wait polls before failing, unless it sets {@code --timeout}. */
    public static final int WAIT_TIMEOUT = 60_000;

    /**
     * A state condition: ready, menu, pack, grounded, stationary, item, world, screen, entity or
     * effect. {@code gone} inverts the conditions that name a value.
     */
    public record WaitFor(String condition, String value, boolean gone, int timeout)
            implements Command {}

    public record WaitBlock(int x, int y, int z, String id, boolean gone, int timeout)
            implements Command {}

    public record WaitPosition(double x, double y, double z, double radius, int timeout)
            implements Command {}

    /** The next frame the game renders after the wait starts. */
    public record WaitFrame(int timeout) implements Command {}

    /**
     * An event after {@code since}, or after the request or batch started when {@code since} is
     * null. Chat matches a substring and sound an exact ID. Other types take no value.
     */
    public record WaitEvent(String type, String value, Long since, int timeout)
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

    public record Target(String op, String ref) implements Command {}

    public record GuiAction(String op, String ref, String text, boolean right, boolean shift)
            implements Command {}

    public record Slot(int slot) implements Command {}

    public record Use() implements Command {}

    public record Attack() implements Command {}

    public record ListOptions() implements Command {}

    /** The client checks names and values against its own options. */
    public record SetOption(String name, String value) implements Command {}

    /** A batch stops at the first failed step unless {@code keepGoing}. */
    public record Batch(boolean keepGoing, List<Command> steps) implements Command {}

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

    private static final String LOOK_AT = "Expected look-at X Y Z or look-at @ref";

    static Command decode(JsonObject o) {
        String op = text(o, "op");
        return switch (op) {
            case "scan" -> {
                String id = text(o, "value");
                if (o.has("radius") && !o.has("at"))
                    yield new Scan(id, range(text(o, "radius"), 32), null);
                var at = o.getAsJsonArray("at");
                if (o.has("radius") || at == null || at.size() != 6)
                    throw new IllegalArgumentException("Expected two scan corners");
                int[] v = new int[6];
                for (int i = 0; i < 6; i++) v[i] = Integer.parseInt(at.get(i).getAsString());
                yield new Scan(id, 0, new Region(v[0], v[1], v[2], v[3], v[4], v[5]));
            }
            case "snapshot" -> new Snapshot();
            case "close" -> new Close();
            case "connect" -> new Connect(range(text(o, "port"), 65535));
            case "reconnect" -> new Reconnect();
            case "disconnect" -> new Disconnect();
            case "screenshot" -> new Screenshot(flag(o, "annotate"));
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
                if (o.has("ref")) yield new Target(op, text(o, "ref"));
                JsonArray at = o.getAsJsonArray("at");
                if (at == null || at.size() != 3) throw new IllegalArgumentException(LOOK_AT);
                yield new LookAt(
                        coordinate(at.get(0).getAsString()),
                        coordinate(at.get(1).getAsString()),
                        coordinate(at.get(2).getAsString()));
            }
            case "slot" ->
                    o.has("ref")
                            ? new Target(op, text(o, "ref"))
                            : new Slot(range(text(o, "slot"), 9));
            case "click", "hover", "fill" ->
                    new GuiAction(
                            op,
                            text(o, "ref"),
                            text(o, "text"),
                            flag(o, "right"),
                            flag(o, "shift"));
            case "use" -> o.has("ref") ? new Target(op, text(o, "ref")) : new Use();
            case "attack" -> o.has("ref") ? new Target(op, text(o, "ref")) : new Attack();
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
                int scanned = 0;
                for (Command step : steps)
                    if (step instanceof Scan scan) scanned += scan.bounds(0, 0, 0).volume();
                if (scanned > Region.MAX_VOLUME)
                    throw new IllegalArgumentException(
                            "Combined batch scans exceed " + Region.MAX_VOLUME + " blocks");
                yield new Batch(flag(o, "continue"), List.copyOf(steps));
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

    /** Event types that {@code wait event} accepts. Chat and sound need a value. */
    public static final Set<String> EVENT_TYPES =
            Set.of(
                    "chat",
                    "sound",
                    "pack",
                    "input",
                    "world_join",
                    "world_leave",
                    "entity_add",
                    "entity_remove",
                    "effect_add",
                    "effect_remove");

    private static Command waitFor(JsonObject o) {
        String kind = text(o, "condition");
        if (kind.equals("ticks")) {
            if (o.has("timeout") || o.has("gone"))
                throw new IllegalArgumentException("wait ticks takes no options");
            return new WaitTicks(range(text(o, "ticks"), 400));
        }
        int timeout = o.has("timeout") ? range(text(o, "timeout"), WAIT_TIMEOUT) : WAIT_TIMEOUT;
        boolean gone = flag(o, "gone");
        if (gone && !List.of("item", "world", "screen", "entity", "effect", "block").contains(kind))
            throw new IllegalArgumentException("wait " + kind + " does not accept --gone");
        return switch (kind) {
            case "block" -> {
                int[] p = blockPosition(o);
                yield new WaitBlock(p[0], p[1], p[2], text(o, "value"), gone, timeout);
            }
            case "position" -> {
                JsonArray at = o.getAsJsonArray("at");
                double x = finite(at.get(0).getAsString()),
                        y = finite(at.get(1).getAsString()),
                        z = finite(at.get(2).getAsString());
                double r = o.has("radius") ? finite(text(o, "radius")) : 0.5;
                if (r < 0) throw new IllegalArgumentException("Negative radius");
                yield new WaitPosition(x, y, z, r, timeout);
            }
            case "frame" -> new WaitFrame(timeout);
            case "event" -> {
                String type = text(o, "type"), value = text(o, "value");
                if (!EVENT_TYPES.contains(type))
                    throw new IllegalArgumentException("Unknown event type: " + type);
                boolean valued = type.equals("chat") || type.equals("sound");
                if (valued == value.isEmpty())
                    throw new IllegalArgumentException(
                            valued
                                    ? "Expected wait event " + type + " VALUE"
                                    : "wait event " + type + " takes no value");
                yield new WaitEvent(
                        type, value, o.has("since") ? cursor(text(o, "since")) : null, timeout);
            }
            case "ready", "menu", "pack", "grounded", "stationary" ->
                    new WaitFor(kind, "", false, timeout);
            case "item", "world", "screen", "entity", "effect", "crosshair" ->
                    new WaitFor(kind, text(o, "value"), gone, timeout);
            default -> throw new IllegalArgumentException("Unknown wait condition: " + kind);
        };
    }

    /** Roughly the CLI form of a command, for error messages. */
    public static String describe(Command command) {
        return switch (command) {
            case Scan c -> {
                var r = c.region();
                yield r == null
                        ? words("scan", c.id(), "--radius", c.radius())
                        : words(
                                "scan",
                                c.id(),
                                "--from",
                                r.x() + "," + r.y() + "," + r.z(),
                                "--to",
                                r.endX() + "," + r.endY() + "," + r.endZ());
            }
            case Snapshot c -> "snapshot";
            case Close c -> "close";
            case Connect c -> "connect " + c.port();
            case Reconnect c -> "reconnect";
            case Disconnect c -> "disconnect";
            case StartRecording c -> "record start " + c.path();
            case StopRecording c -> "record stop";
            case Screenshot c -> c.annotate() ? "screenshot --annotate" : "screenshot";
            case Events c -> "events";
            case InspectBlock c -> words("inspect", c.x(), c.y(), c.z());
            case InspectRef c -> words("inspect", c.ref());
            case WaitTicks c -> words("wait ticks", c.ticks());
            case WaitFor c ->
                    words("wait", c.condition(), c.value(), gone(c.gone()), timeout(c.timeout()));
            case WaitBlock c ->
                    words(
                            "wait block",
                            c.x(),
                            c.y(),
                            c.z(),
                            c.id(),
                            gone(c.gone()),
                            timeout(c.timeout()));
            case WaitPosition c ->
                    words(
                            "wait position",
                            c.x(),
                            c.y(),
                            c.z(),
                            "--radius",
                            c.radius(),
                            timeout(c.timeout()));
            case WaitFrame c -> words("wait frame", timeout(c.timeout()));
            case WaitEvent c ->
                    words(
                            "wait event",
                            c.type(),
                            c.value(),
                            c.since() != null ? "--since " + c.since() : "",
                            timeout(c.timeout()));
            case KeyDown c -> words("keydown", c.key());
            case KeyUp c -> words("keyup", c.key());
            case Move c -> words("move", c.key(), c.ticks());
            case Press c -> words("press", c.key());
            case Type c -> words("type", c.text());
            case Mouse c -> words("mouse", String.join(" ", c.args()));
            case ServerCommand c -> words("command", c.text());
            case Look c -> words("look", c.yaw(), c.pitch());
            case LookAt c -> words("look-at", c.x(), c.y(), c.z());
            case Target c -> words(c.op(), c.ref());
            case GuiAction c ->
                    words(
                            c.op(),
                            c.ref(),
                            c.text(),
                            c.right() ? "--right" : "",
                            c.shift() ? "--shift" : "");
            case Slot c -> words("slot", c.slot());
            case Use c -> "use";
            case Attack c -> "attack";
            case ListOptions c -> "options";
            case SetOption c -> words("options", c.name(), c.value());
            case Batch c -> "batch";
            case Invalid c -> c.error().toString();
        };
    }

    private static String gone(boolean gone) {
        return gone ? "--gone" : "";
    }

    private static String timeout(int ms) {
        return ms == WAIT_TIMEOUT ? "" : "--timeout " + ms;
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
