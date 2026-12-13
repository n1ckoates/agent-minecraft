package dev.agentmc;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.google.gson.*;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/** Normalize command lines before sending them. Screenshot paths stay in the CLI. */
record Batch(List<Step> steps, boolean bail) {
    record Step(List<String> args, Path destination) {
        void publish(JsonObject result, Path session) throws IOException {
            if (destination == null || result.has("error")) return;
            String file = result.remove("file").getAsString();
            if (!file.matches("frame-[0-9]+[.]png"))
                throw new IOException("Unexpected screenshot path");
            Files.move(session.resolve(file), destination, StandardCopyOption.REPLACE_EXISTING);
            result.addProperty("path", destination.toString());
        }
    }

    static Batch parse(List<String> args, InputStream input) throws IOException {
        var steps = new ArrayList<Step>();
        boolean bail = false;
        for (String line : args) {
            if (line.equals("--bail")) {
                bail = true;
                continue;
            }
            if (line.equals("--json")) continue;
            steps.add(step(split(line.strip())));
        }
        if (steps.isEmpty()) {
            if (input == System.in && System.console() != null)
                throw new IllegalArgumentException("Supply batch commands or pipe JSON on stdin");
            JsonElement json = JsonParser.parseReader(new InputStreamReader(input, UTF_8));
            if (!json.isJsonArray())
                throw new IllegalArgumentException("Expected a JSON array of argument arrays");
            for (var item : json.getAsJsonArray()) {
                var words = new ArrayList<String>();
                if (!item.isJsonArray())
                    throw new IllegalArgumentException("Expected argument arrays");
                for (var word : item.getAsJsonArray()) {
                    if (!word.isJsonPrimitive() || word.getAsJsonPrimitive().isBoolean())
                        throw new IllegalArgumentException("Expected strings or numbers");
                    words.add(word.getAsString());
                }
                steps.add(step(words));
            }
        }
        if (steps.isEmpty() || steps.size() > 256)
            throw new IllegalArgumentException("Batch needs 1–256 commands");
        return new Batch(List.copyOf(steps), bail);
    }

    // The outer shell has already quoted each step. Free-text operands consume the rest.
    private static List<String> split(String line) {
        int limit =
                line.matches("^(command|screenshot)\\s+.*")
                        ? 2
                        : line.matches("^wait\\s+chat\\s+.*") ? 3 : 0;
        return List.of(line.split("\\s+", limit));
    }

    static Step step(List<String> a) throws IOException {
        if (a.isEmpty()) throw new IllegalArgumentException("Empty command");
        int n = a.size();
        String op = a.getFirst();
        switch (op) {
            case "command" -> {
                String command = String.join(" ", a.subList(1, n)).replaceFirst("^/", "");
                if (command.isBlank()
                        || command.length() > 256
                        || command.chars().anyMatch(Character::isISOControl))
                    throw new IllegalArgumentException("Invalid command");
                return new Step(List.of(op, command), null);
            }
            case "use", "screenshot" -> {
                boolean timed = op.equals("use");
                if (timed && n == 1) break;
                if (timed
                        ? n != 5 || !a.get(1).equals("--capture") || !a.get(3).equals("--ticks")
                        : n != 2) throw new IllegalArgumentException(Main.HELP);
                Path dest = Path.of(a.get(timed ? 2 : 1)).toAbsolutePath().normalize();
                if (!dest.toString().endsWith(".png"))
                    throw new IllegalArgumentException("Expected a .png file");
                Files.createDirectories(dest.getParent());
                return new Step(timed ? List.of(op, a.get(4)) : List.of(op), dest);
            }
            case "wait" -> {
                if (!(n == 2 && List.of("menu", "ready").contains(a.get(1))
                        || n == 3
                                && List.of("ticks", "world", "screen", "effect", "item", "chat")
                                        .contains(a.get(1))))
                    throw new IllegalArgumentException(Main.HELP);
            }
            default -> {
                int count =
                        switch (op) {
                            case "attack", "snapshot" -> 1;
                            case "slot", "keydown", "keyup" -> 2;
                            case "look", "move" -> 3;
                            default ->
                                    throw new IllegalArgumentException(
                                            "Unknown or non-batchable command: "
                                                    + op
                                                    + " (see --help)");
                        };
                if (n != count) throw new IllegalArgumentException(Main.HELP);
            }
        }
        return new Step(List.copyOf(a), null);
    }

    List<String> wire() {
        return List.of(
                "batch",
                Boolean.toString(bail),
                new Gson().toJson(steps.stream().map(Step::args).toList()));
    }

    void publish(JsonObject response, Path session) throws IOException {
        JsonArray results = response.getAsJsonArray("results");
        for (int i = 0; i < results.size(); i++)
            steps.get(i).publish(results.get(i).getAsJsonObject(), session);
    }
}
