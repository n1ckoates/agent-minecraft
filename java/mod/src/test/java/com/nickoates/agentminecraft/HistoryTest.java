package com.nickoates.agentminecraft;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

class HistoryTest {
    @Test
    void repeatedMessagesHaveDistinctCursors() {
        History h = new History(2);
        for (int i = 0; i < 3; i++) {
            JsonObject line = new JsonObject();
            line.addProperty("text", "same line");
            h.append(42, "chat", line);
        }
        assertEquals(1, h.read(0).get("dropped").getAsInt());
        assertEquals(2, h.read(1).getAsJsonArray("events").size());
        assertEquals(3, h.match(2, "chat", "same").get("seq").getAsLong());
        assertNull(h.match(3, "chat", "same"));
        assertEquals(2, h.match(0, "chat", "").get("seq").getAsLong());
        assertNull(h.match(0, "sound", ""));
        assertThrows(IllegalArgumentException.class, () -> h.read(4));
        h.clear();
        assertEquals(3, h.cursor());
        assertEquals(0, h.read(-1).get("dropped").getAsInt());
        assertNull(h.match(0, "chat", "line"));
    }
}
