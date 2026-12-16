package com.nickoates.agentminecraft.preview;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;

import java.io.IOException;
import java.util.*;
import java.util.function.Predicate;

/**
 * Cross-file checks for a resource pack layered over vanilla: model inheritance and texture
 * aliases, item and blockstate model references, sound files and events, and animation metadata.
 * Knows nothing about the game, so it runs on plain files in tests; {@link EffectLab} adds the
 * client's own codecs on top.
 *
 * <p>Failures are what the client would draw as the magenta and black checkerboard, play as
 * silence, or refuse to load. Warnings are what may be intended, such as an unused model.
 */
final class PackCheck {
    /** Resources named {@code namespace:path/with.ext}, overlay first. */
    interface Source {
        /** The topmost copy, or null. */
        byte[] read(String id) throws IOException;

        /** Whether the topmost copy comes from the pack under test rather than vanilla. */
        boolean inPack(String id);

        /** Every resource under {@code assets/<ns>/<folder>/} ending in {@code suffix}. */
        Collection<String> list(String folder, String suffix, boolean packOnly) throws IOException;

        /** Namespaces the pack under test provides. */
        Collection<String> namespaces();
    }

    final Set<String> failures = new LinkedHashSet<>();
    final Set<String> warnings = new LinkedHashSet<>();
    final Map<String, Integer> counts = new TreeMap<>();

    private final Source source;
    private final Predicate<String> knownEvent;
    private final Map<String, Optional<JsonObject>> modelCache = new HashMap<>();
    private final Set<String> broken = new HashSet<>();
    /** Model id to the item or blockstate that first asked for it. */
    private final Map<String, String> roots = new LinkedHashMap<>();

    /**
     * @param knownEvent built-in sound events, which live in the asset index rather than in the
     *     client JAR; null when unknown
     */
    PackCheck(Source source, Predicate<String> knownEvent) {
        this.source = source;
        this.knownEvent = knownEvent;
    }

    PackCheck run() throws IOException {
        definitions("items");
        definitions("blockstates");
        models();
        animations();
        sounds();
        return this;
    }

    private void fail(String message) {
        failures.add(message);
    }

    private void warn(String message) {
        warnings.add(message);
    }

    private void count(String kind) {
        counts.merge(kind, 1, Integer::sum);
    }

    static String id(String value) {
        return value.contains(":") ? value : "minecraft:" + value;
    }

    /** {@code ns:folder/path.ext} for an ID. */
    static String file(String folder, String id, String ext) {
        String[] parts = id(id).split(":", 2);
        return parts[0] + ":" + folder + "/" + parts[1] + ext;
    }

    /** The ID inside {@code ns:folder/path.ext}. */
    private static String strip(String file, String folder, String ext) {
        String[] parts = file.split(":", 2);
        return parts[0] + ":" + parts[1].substring(folder.length() + 1, parts[1].length() - ext.length());
    }

    private static boolean validId(String value) {
        return id(value).matches("[a-z0-9_.-]+:[a-z0-9_./-]+");
    }

    private JsonElement parse(String file) throws IOException {
        byte[] data = source.read(file);
        if (data == null) return null;
        return JsonParser.parseString(new String(data, UTF_8));
    }

    // ---- item definitions and blockstates

    private void definitions(String folder) throws IOException {
        for (String file : source.list(folder, ".json", false)) {
            boolean ours = source.inPack(file);
            String name = strip(file, folder, ".json");
            List<String> refs;
            try {
                JsonElement json = parse(file);
                if (!json.isJsonObject()) throw new JsonParseException("not an object");
                refs = folder.equals("items") ? itemModels(json) : blockstateModels(json.getAsJsonObject(), ours);
            } catch (RuntimeException e) {
                if (ours) fail(folder + "/" + name + ": " + e.getMessage());
                continue;
            }
            if (!ours) {
                // A vanilla definition still reaches a pack's replacement of a vanilla model.
                for (String ref : refs) if (validId(ref)) roots.putIfAbsent(id(ref), folder + "/" + name);
                continue;
            }
            count(folder);
            for (String ref : refs) {
                if (!validId(ref)) {
                    fail(folder + "/" + name + " -> invalid model id '" + ref + "'");
                    continue;
                }
                roots.putIfAbsent(id(ref), folder + "/" + name);
                if (!builtin(ref) && source.read(file("models", ref, ".json")) == null)
                    fail(folder + "/" + name + " -> missing model " + id(ref));
            }
        }
    }

    /** Model IDs in an item definition, including the base of special models. */
    static List<String> itemModels(JsonElement json) {
        List<String> found = new ArrayList<>();
        if (json.isJsonArray()) json.getAsJsonArray().forEach(e -> found.addAll(itemModels(e)));
        if (!json.isJsonObject()) return found;
        JsonObject o = json.getAsJsonObject();
        String type = o.has("type") && o.get("type").isJsonPrimitive() ? ItemModels.bare(o.get("type").getAsString()) : "";
        for (var e : o.entrySet()) {
            boolean primitive = e.getValue().isJsonPrimitive();
            if (primitive && e.getKey().equals("model") || primitive && type.equals("special") && e.getKey().equals("base"))
                found.add(e.getValue().getAsString());
            else found.addAll(itemModels(e.getValue()));
        }
        return found;
    }

    /** Model IDs in a blockstate file, checking its shape on the way. */
    static List<String> blockstateModels(JsonObject json, boolean strict) {
        List<String> found = new ArrayList<>();
        boolean variants = json.has("variants"), multipart = json.has("multipart");
        if (strict && !variants && !multipart) throw new JsonParseException("needs 'variants' or 'multipart'");
        if (variants) {
            if (!json.get("variants").isJsonObject()) throw new JsonParseException("'variants' must be an object");
            for (var e : json.getAsJsonObject("variants").entrySet())
                variant(e.getValue(), "variant '" + e.getKey() + "'", found);
        }
        if (multipart) {
            if (!json.get("multipart").isJsonArray()) throw new JsonParseException("'multipart' must be a list");
            int i = 0;
            for (JsonElement part : json.getAsJsonArray("multipart")) {
                if (!part.isJsonObject() || !part.getAsJsonObject().has("apply"))
                    throw new JsonParseException("multipart entry " + i + " needs 'apply'");
                variant(part.getAsJsonObject().get("apply"), "multipart entry " + i, found);
                i++;
            }
        }
        return found;
    }

    private static void variant(JsonElement value, String where, List<String> found) {
        List<JsonElement> options = new ArrayList<>();
        if (value.isJsonArray()) value.getAsJsonArray().forEach(options::add);
        else options.add(value);
        if (options.isEmpty()) throw new JsonParseException(where + " has no models");
        for (JsonElement option : options) {
            if (!option.isJsonObject()
                    || !option.getAsJsonObject().has("model")
                    || !option.getAsJsonObject().get("model").isJsonPrimitive())
                throw new JsonParseException(where + " needs a 'model' string");
            found.add(option.getAsJsonObject().get("model").getAsString());
        }
    }

    // ---- models

    private static boolean builtin(String id) {
        return ItemModels.bare(id(id)).startsWith("builtin/");
    }

    private JsonObject model(String id) {
        return modelCache
                .computeIfAbsent(
                        id(id),
                        key -> {
                            try {
                                JsonElement json = parse(file("models", key, ".json"));
                                if (json == null) return Optional.empty();
                                if (!json.isJsonObject()) throw new JsonParseException("not an object");
                                return Optional.of(json.getAsJsonObject());
                            } catch (IOException | RuntimeException e) {
                                broken.add(key);
                                if (source.inPack(file("models", key, ".json"))) fail("models/" + key + ": " + e.getMessage());
                                return Optional.empty();
                            }
                        })
                .orElse(null);
    }

    private static String parent(JsonObject model) {
        JsonElement p = model.get("parent");
        return p != null && p.isJsonPrimitive() ? id(p.getAsString()) : null;
    }

    /** A model and its ancestors, nearest first, ending before any builtin parent. */
    record Chain(List<String> ids, List<JsonObject> models, String builtin, String problem) {
        boolean generated() {
            return "minecraft:builtin/generated".equals(builtin);
        }
    }

    Chain chain(String start) {
        List<String> ids = new ArrayList<>();
        List<JsonObject> models = new ArrayList<>();
        for (String at = id(start); at != null; ) {
            if (builtin(at)) return new Chain(ids, models, at, null);
            int seen = ids.indexOf(at);
            if (seen >= 0) {
                // Start the loop at its first ID alphabetically, so it reads the same from any member.
                List<String> loop = new ArrayList<>(ids.subList(seen, ids.size()));
                Collections.rotate(loop, -loop.indexOf(Collections.min(loop)));
                loop.add(loop.getFirst());
                return new Chain(ids, models, null, "parent cycle " + String.join(" -> ", loop));
            }
            JsonObject json = model(at);
            if (json == null)
                return new Chain(
                        ids,
                        models,
                        null,
                        broken.contains(at)
                                ? "invalid ancestor " + at
                                : ids.isEmpty() ? "missing model " + at : "missing parent " + at);
            ids.add(at);
            models.add(json);
            at = parent(json);
        }
        return new Chain(ids, models, null, null);
    }

    private void models() throws IOException {
        Collection<String> files = source.list("models", ".json", false);
        Set<String> parents = new HashSet<>();
        List<String> ours = new ArrayList<>();
        for (String file : files) {
            String name = strip(file, "models", ".json");
            boolean pack = source.inPack(file);
            if (pack) ours.add(name);
            // Vanilla models matter only as parents of pack models, and those load on demand.
            if (!pack) continue;
            JsonObject json = model(name);
            if (json == null) continue;
            count("models");
            if (json.has("parent") && !(json.get("parent").isJsonPrimitive() && validId(json.get("parent").getAsString())))
                fail("models/" + name + ": invalid parent " + json.get("parent"));
            else if (parent(json) != null) parents.add(parent(json));
            literals(name, json);
        }
        Set<String> reported = new HashSet<>();
        for (String name : ours) {
            Chain chain = chain(name);
            if (chain.problem() != null && reported.add(chain.problem()))
                fail("models/" + name + " -> " + chain.problem());
        }
        for (var root : roots.entrySet()) {
            String name = root.getKey();
            if (builtin(name)) continue;
            Chain chain = chain(name);
            if (chain.problem() != null) {
                if (!chain.ids().isEmpty() && !reported.contains(chain.problem()) && touchesPack(chain)) {
                    reported.add(chain.problem());
                    fail("models/" + name + " -> " + chain.problem());
                }
                continue;
            }
            if (touchesPack(chain)) textures(name, chain, true, root.getValue());
        }
        for (String name : ours) {
            if (roots.containsKey(name) || parents.contains(name) || vanillaParent(name)) continue;
            Chain chain = chain(name);
            if (chain.problem() == null) textures(name, chain, false, null);
        }
    }

    private final Map<String, Boolean> vanillaParents = new HashMap<>();

    /** Whether a pack model replaces a vanilla template that other vanilla models inherit from. */
    private boolean vanillaParent(String name) throws IOException {
        if (!name.startsWith("minecraft:")) return false;
        if (vanillaParents.isEmpty()) {
            vanillaParents.put("", true);
            for (String file : source.list("models", ".json", false)) {
                String child = strip(file, "models", ".json");
                JsonObject json = model(child);
                if (json != null && parent(json) != null) vanillaParents.put(parent(json), true);
            }
        }
        return vanillaParents.containsKey(name);
    }

    private boolean touchesPack(Chain chain) {
        for (String id : chain.ids()) if (source.inPack(file("models", id, ".json"))) return true;
        return false;
    }

    /** Textures a model names directly must exist, used or not. */
    private void literals(String name, JsonObject json) throws IOException {
        if (!json.has("textures")) return;
        if (!json.get("textures").isJsonObject()) {
            fail("models/" + name + ": 'textures' must be an object");
            return;
        }
        for (var slot : json.getAsJsonObject("textures").entrySet()) {
            String value = sprite(slot.getValue());
            if (value == null) {
                fail("models/" + name + ": texture '" + slot.getKey() + "' must be a string or {\"sprite\": ...}");
                continue;
            }
            if (value.startsWith("#")) continue;
            if (!validId(value)) fail("models/" + name + ": texture '" + slot.getKey() + "' has invalid id '" + value + "'");
            else if (source.read(file("textures", value, ".png")) == null)
                fail("models/" + name + " -> missing texture " + id(value));
        }
    }

    private static String sprite(JsonElement value) {
        if (value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()) return value.getAsString();
        if (value.isJsonObject() && value.getAsJsonObject().has("sprite") && value.getAsJsonObject().get("sprite").isJsonPrimitive())
            return value.getAsJsonObject().get("sprite").getAsString();
        return null;
    }

    /**
     * Resolves every slot a model's faces or generated layers draw with. Unresolved slots draw the
     * checkerboard. A reachable model fails; an unused one only warns, as it may be a template.
     */
    private void textures(String name, Chain chain, boolean reachable, String usedBy) throws IOException {
        Map<String, JsonElement> slots = new LinkedHashMap<>();
        JsonArray elements = null;
        for (JsonObject m : chain.models()) {
            if (m.has("textures") && m.get("textures").isJsonObject())
                for (var e : m.getAsJsonObject("textures").entrySet()) slots.putIfAbsent(e.getKey(), e.getValue());
            if (elements == null && m.has("elements") && m.get("elements").isJsonArray()) elements = m.getAsJsonArray("elements");
        }
        Map<String, String> used = new LinkedHashMap<>();
        if (elements != null) {
            for (JsonElement e : elements) {
                if (!e.isJsonObject() || !e.getAsJsonObject().has("faces")) continue;
                JsonElement faces = e.getAsJsonObject().get("faces");
                if (!faces.isJsonObject()) continue;
                for (var face : faces.getAsJsonObject().entrySet()) {
                    JsonElement texture = face.getValue().isJsonObject() ? face.getValue().getAsJsonObject().get("texture") : null;
                    if (texture == null || !texture.isJsonPrimitive()) continue;
                    // The client strips one leading '#': "sheet" and "#sheet" mean the same slot.
                    String slot = texture.getAsString().replaceFirst("^#", "");
                    used.putIfAbsent(slot, face.getKey() + " face");
                }
            }
        } else if (chain.generated()) {
            for (int i = 0; slots.containsKey("layer" + i); i++) used.put("layer" + i, "generated layer");
        }
        String where = "models/" + name + (reachable ? "" : " (unused by any item or blockstate)");
        String suffix = usedBy == null ? "" : ", used by " + usedBy;
        for (var u : used.entrySet()) {
            String problem = resolve(slots, u.getKey());
            if (problem != null) {
                String message = where + " -> " + u.getValue() + " texture #" + u.getKey() + " " + problem + suffix;
                if (reachable) fail(message);
                else warn(message);
            }
        }
        if (!reachable) return;
        for (String slot : slots.keySet())
            if (!used.containsKey(slot) && resolve(slots, slot) != null && !slots.get(slot).isJsonNull())
                warn(where + " -> texture #" + slot + " " + resolve(slots, slot) + suffix);
    }

    /** Null when the slot leads to a texture that exists, else why it shows the checkerboard. */
    private String resolve(Map<String, JsonElement> slots, String slot) throws IOException {
        List<String> path = new ArrayList<>();
        String at = "#" + slot;
        while (at.startsWith("#")) {
            String key = at.substring(1);
            if (path.contains(key)) {
                path.add(key);
                return "is an alias cycle #" + String.join(" -> #", path);
            }
            path.add(key);
            JsonElement next = slots.get(key);
            if (next == null)
                return path.size() == 1
                        ? "is not defined (checkerboard)"
                        : "leads to undefined #" + key + " (checkerboard)";
            at = sprite(next);
            if (at == null) return "has an invalid value";
        }
        if (!validId(at)) return "names invalid texture id '" + at + "'";
        if (source.read(file("textures", at, ".png")) == null) return "names missing texture " + id(at);
        return null;
    }

    // ---- texture metadata

    private void animations() throws IOException {
        for (String file : source.list("textures", ".png.mcmeta", true)) {
            String name = strip(file, "textures", ".png.mcmeta");
            String where = "textures/" + name + ".png.mcmeta";
            count("texture metadata");
            JsonObject meta;
            try {
                JsonElement json = parse(file);
                if (!json.isJsonObject()) throw new JsonParseException("not an object");
                meta = json.getAsJsonObject();
            } catch (RuntimeException e) {
                fail(where + ": " + e.getMessage());
                continue;
            }
            byte[] png = source.read(file("textures", name, ".png"));
            if (png == null) {
                warn(where + ": no matching texture");
                continue;
            }
            int[] size = pngSize(png);
            if (size == null) {
                fail("textures/" + name + ".png: not a PNG");
                continue;
            }
            if (!meta.has("animation")) continue;
            for (String problem : animation(meta.get("animation"), size[0], size[1])) fail(where + ": " + problem);
        }
    }

    static int[] pngSize(byte[] png) {
        byte[] magic = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n'};
        if (png.length < 24 || !Arrays.equals(Arrays.copyOf(png, 8), magic)) return null;
        if (!new String(png, 12, 4, UTF_8).equals("IHDR")) return null;
        return new int[] {intAt(png, 16), intAt(png, 20)};
    }

    private static int intAt(byte[] b, int i) {
        return (b[i] & 0xff) << 24 | (b[i + 1] & 0xff) << 16 | (b[i + 2] & 0xff) << 8 | b[i + 3] & 0xff;
    }

    /** What the client's sprite loader would reject in an animation section for a w×h image. */
    static List<String> animation(JsonElement section, int w, int h) {
        List<String> problems = new ArrayList<>();
        if (!section.isJsonObject()) return List.of("'animation' must be an object");
        JsonObject a = section.getAsJsonObject();
        Integer fw = positive(a, "width", problems), fh = positive(a, "height", problems);
        positive(a, "frametime", problems);
        if (a.has("interpolate") && !(a.get("interpolate").isJsonPrimitive() && a.getAsJsonPrimitive("interpolate").isBoolean()))
            problems.add("'interpolate' must be true or false");
        if (!problems.isEmpty()) return problems;
        int frameW = fw != null ? fw : fh != null ? w : Math.min(w, h);
        int frameH = fh != null ? fh : fw != null ? h : Math.min(w, h);
        if (w % frameW != 0 || h % frameH != 0) {
            problems.add("image " + w + "x" + h + " is not a multiple of frame size " + frameW + "x" + frameH);
            return problems;
        }
        int frames = w / frameW * (h / frameH);
        if (!a.has("frames")) return problems;
        if (!a.get("frames").isJsonArray()) return List.of("'frames' must be a list");
        int i = 0;
        for (JsonElement f : a.getAsJsonArray("frames")) {
            JsonElement index = f;
            if (f.isJsonObject()) {
                index = f.getAsJsonObject().get("index");
                positive(f.getAsJsonObject(), "time", problems);
            }
            if (index == null || !index.isJsonPrimitive() || !index.getAsJsonPrimitive().isNumber() || !integral(index))
                problems.add("frame " + i + " needs an integer index");
            else if (index.getAsInt() < 0 || index.getAsInt() >= frames)
                problems.add("frame " + i + " index " + index.getAsInt() + " is outside 0.." + (frames - 1));
            i++;
        }
        return problems;
    }

    private static boolean integral(JsonElement e) {
        double d = e.getAsDouble();
        return d == Math.rint(d);
    }

    private static Integer positive(JsonObject o, String key, List<String> problems) {
        if (!o.has(key)) return null;
        JsonElement e = o.get(key);
        if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() && integral(e) && e.getAsDouble() >= 1)
            return e.getAsInt();
        problems.add("'" + key + "' must be a positive integer, not " + e);
        return null;
    }

    // ---- sounds

    private void sounds() throws IOException {
        Map<String, JsonObject> files = new TreeMap<>();
        Set<String> events = new HashSet<>();
        for (String ns : source.namespaces()) {
            String file = ns + ":sounds.json";
            if (!source.inPack(file)) continue;
            try {
                JsonElement json = parse(file);
                if (!json.isJsonObject()) throw new JsonParseException("not an object");
                files.put(ns, json.getAsJsonObject());
                for (String key : json.getAsJsonObject().keySet()) events.add(ns + ":" + key);
            } catch (RuntimeException e) {
                fail(ns + ":sounds.json: " + e.getMessage());
            }
        }
        Set<String> unverified = new TreeSet<>();
        for (var entry : files.entrySet()) {
            String ns = entry.getKey();
            for (var event : entry.getValue().entrySet()) {
                String where = ns + ":sounds.json " + event.getKey();
                count("sound events");
                if (!validId(ns + ":" + event.getKey())) fail(where + ": invalid event name");
                if (!event.getValue().isJsonObject()) {
                    fail(where + ": must be an object");
                    continue;
                }
                JsonObject e = event.getValue().getAsJsonObject();
                if (e.has("replace") && !(e.get("replace").isJsonPrimitive() && e.getAsJsonPrimitive("replace").isBoolean()))
                    fail(where + ": 'replace' must be true or false");
                if (e.has("subtitle") && !(e.get("subtitle").isJsonPrimitive() && e.getAsJsonPrimitive("subtitle").isString()))
                    fail(where + ": 'subtitle' must be a string");
                if (!e.has("sounds")) continue;
                if (!e.get("sounds").isJsonArray()) {
                    fail(where + ": 'sounds' must be a list");
                    continue;
                }
                for (JsonElement s : e.getAsJsonArray("sounds")) sound(where, s, events, unverified);
            }
        }
        if (!unverified.isEmpty())
            warn("not verified, as built-in sounds are not in the client JAR: " + String.join(", ", unverified));
    }

    private void sound(String where, JsonElement s, Set<String> events, Set<String> unverified) throws IOException {
        String name, type = "file";
        if (s.isJsonPrimitive() && s.getAsJsonPrimitive().isString()) name = s.getAsString();
        else if (s.isJsonObject()) {
            JsonObject o = s.getAsJsonObject();
            if (!o.has("name") || !(o.get("name").isJsonPrimitive() && o.getAsJsonPrimitive("name").isString())) {
                fail(where + ": sound entry needs a 'name' string");
                return;
            }
            name = o.get("name").getAsString();
            if (o.has("type")) {
                type = o.get("type").isJsonPrimitive() ? o.get("type").getAsString() : "";
                if (!type.equals("file") && !type.equals("event")) {
                    fail(where + ": " + name + " has type " + o.get("type") + "; use \"file\" or \"event\"");
                    return;
                }
            }
            for (String key : List.of("preload", "stream"))
                if (o.has(key) && !(o.get(key).isJsonPrimitive() && o.getAsJsonPrimitive(key).isBoolean()))
                    fail(where + ": " + name + " '" + key + "' must be true or false");
            for (String key : List.of("weight", "attenuation_distance"))
                if (o.has(key) && !(o.get(key).isJsonPrimitive() && o.getAsJsonPrimitive(key).isNumber() && integral(o.get(key))))
                    fail(where + ": " + name + " '" + key + "' must be an integer");
        } else {
            fail(where + ": sound entry must be a name or an object");
            return;
        }
        if (!validId(name)) {
            fail(where + ": invalid sound name '" + name + "'");
            return;
        }
        String full = id(name);
        if (type.equals("event")) {
            if (events.contains(full) || knownEvent != null && knownEvent.test(full)) return;
            // Some built-in events exist only in the asset index's sounds.json.
            if (full.startsWith("minecraft:")) unverified.add("event " + full);
            else fail(where + " -> missing sound event " + full);
            return;
        }
        if (source.read(file("sounds", full, ".ogg")) != null) return;
        // Built-in sounds live in the asset index, not in the client JAR.
        if (full.startsWith("minecraft:")) unverified.add(full);
        else fail(where + " -> missing sound file " + file("sounds", full, ".ogg"));
    }
}
