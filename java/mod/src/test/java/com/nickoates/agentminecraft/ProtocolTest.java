package com.nickoates.agentminecraft;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;
import com.nickoates.agentminecraft.Protocol.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProtocolTest {
    /** The Go tests read the same cases. */
    @Test
    void typedAndPositionalRequestsMatch() throws IOException {
        JsonArray cases;
        try (var in = getClass().getResourceAsStream("/protocol-cases.json")) {
            cases =
                    JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8))
                            .getAsJsonArray();
        }
        assertFalse(cases.isEmpty());
        for (JsonElement e : cases) {
            JsonObject c = e.getAsJsonObject();
            JsonObject typed = c.getAsJsonObject("request").deepCopy();
            typed.addProperty("v", Protocol.VERSION);
            Command command = Protocol.parse(typed.toString());
            assertFalse(command instanceof Invalid, c.toString());
            assertEquals(command, Protocol.parse(c.get("legacy").toString()), c.toString());
        }
    }

    @Test
    void requestsBecomeTypedCommands() {
        assertEquals(
                new Batch(
                        true,
                        List.of(
                                new WaitEvent("chat", "first round", null, true),
                                new WaitEvent("sound", "demo:toast", 7L, false),
                                new WaitPosition(0.5, 64, 0.5, 0.5),
                                new Move("forward", 20),
                                new LookAtEntity("42"))),
                Protocol.parse(
                        """
                        {"v":2,"op":"batch","bail":true,"steps":[
                          {"op":"wait","condition":"chat","value":"first round","new":true},
                          {"op":"wait","condition":"sound","value":"demo:toast","since":"7"},
                          {"op":"wait","condition":"position","at":["0.5","64","0.5"]},
                          {"op":"move","key":"forward","ticks":20},
                          {"op":"look-at","entity":"42"}]}
                        """));
        assertEquals(
                new StartRecording("/tmp/a.mp4", 30, false),
                parse("['record','start','/tmp/a.mp4','30','false']"));
        assertEquals(new Events(-1, true), parse("['events','clear']"));
        assertEquals(
                "wait chat hi --since 4", Protocol.describe(new WaitEvent("chat", "hi", 4L, true)));
    }

    @Test
    void gameRulesFailWithTheClientMessages() {
        String[][] cases = {
            {"IllegalArgumentException: Expected 1 to 9", "{'v':2,'op':'slot','slot':'10'}"},
            {"IllegalArgumentException: Expected 1 to 400", "['wait','ticks','401']"},
            {"IllegalArgumentException: Expected 1 to 65535", "['connect','0']"},
            {
                "IllegalArgumentException: Expected finite yaw and pitch in [-90,90]",
                "['look',0,91]"
            },
            {
                "IllegalArgumentException: Expected look-at X Y Z or look-at entity ID",
                "['look-at','1','NaN','3']"
            },
            {
                "IllegalArgumentException: Negative radius",
                "['wait','position',0,0,0,'--radius',-1]"
            },
            {"IllegalArgumentException: Negative event cursor", "['events','--since','-1']"},
            {"NumberFormatException: For input string: \"x\"", "['slot','x']"},
            {"IllegalArgumentException: Unknown action", "['fly']"},
            {"IllegalArgumentException: Unknown wait condition: rain", "['wait','rain']"},
            {"IllegalArgumentException: Unsupported protocol version 3", "{'v':3,'op':'use'}"},
            {"IllegalArgumentException: Unsupported protocol version 0", "{'op':'use'}"},
        };
        for (String[] c : cases) {
            var error = assertThrows(RuntimeException.class, () -> parse(c[1]), c[1]);
            assertEquals("java.lang." + c[0], error.toString(), c[1]);
        }
    }

    /** Earlier steps still run when a later one is invalid, as with positional batches. */
    @Test
    void invalidBatchStepsFailInPlace() {
        for (String line :
                List.of(
                        "{'v':2,'op':'batch','steps':[{'op':'use'},{'op':'slot','slot':'0'},"
                                + "{'op':'batch','steps':[]}]}",
                        "['batch','false',"
                                + "'[[\\'use\\'],[\\'slot\\',\\'0\\'],"
                                + "[\\'batch\\',\\'true\\',\\'[]\\']]']")) {
            var batch = assertInstanceOf(Batch.class, parse(line), line);
            assertFalse(batch.bail());
            assertEquals(new Use(), batch.steps().get(0));
            assertEquals(
                    "java.lang.IllegalArgumentException: Expected 1 to 9",
                    assertInstanceOf(Invalid.class, batch.steps().get(1)).error().toString());
            assertEquals(
                    "java.lang.IllegalArgumentException: Unknown action",
                    assertInstanceOf(Invalid.class, batch.steps().get(2)).error().toString());
        }
    }

    /** Single quotes stand for double quotes, and {@code \\'} for an escaped one. */
    private static Command parse(String json) {
        return Protocol.parse(json.replace("\\'", "\\\"").replace('\'', '"'));
    }
}
