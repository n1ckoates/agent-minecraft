package com.nickoates.agentminecraft;

import com.google.gson.*;

import java.util.ArrayDeque;

/** Bounded, ordered, session-local observations. Clearing never recycles a cursor. */
public final class History {
    private final int limit;
    private final ArrayDeque<JsonObject> rows = new ArrayDeque<>();
    private long cursor, cleared;

    public History(int limit) {
        if (limit < 1) throw new IllegalArgumentException("Expected positive capacity");
        this.limit = limit;
    }

    public synchronized long cursor() {
        return cursor;
    }

    public synchronized void append(long tick, String type, JsonObject data) {
        data.addProperty("seq", ++cursor);
        data.addProperty("tick", tick);
        data.addProperty("type", type);
        if (rows.size() >= limit) rows.removeFirst();
        rows.addLast(data);
    }

    public synchronized void clear() {
        rows.clear();
        cleared = cursor;
    }

    public synchronized JsonObject read(long since) {
        if (since == -1) since = cleared;
        validate(since);
        JsonObject result = new JsonObject();
        result.addProperty("cursor", cursor);
        result.addProperty("dropped", Math.max(0, cursor - rows.size() - since));
        JsonArray events = new JsonArray();
        for (var row : rows) if (row.get("seq").getAsLong() > since) events.add(row);
        result.add("events", events);
        return result;
    }

    public synchronized JsonObject match(long since, String kind, String value) {
        validate(since);
        for (var it = rows.descendingIterator(); it.hasNext(); ) {
            JsonObject row = it.next();
            if (row.get("seq").getAsLong() <= since) break;
            if (!kind.equals(row.get("type").getAsString())) continue;
            if (kind.equals("chat")
                    ? row.get("text").getAsString().contains(value)
                    : row.get("id").getAsString().equals(value)) return row;
        }
        return null;
    }

    private void validate(long since) {
        if (since < 0 || since > cursor)
            throw new IllegalArgumentException("Invalid event cursor for this client");
    }
}
