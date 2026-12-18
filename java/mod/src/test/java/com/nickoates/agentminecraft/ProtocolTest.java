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
    void sharedRequestsDecode() throws IOException {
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
            if (command instanceof Batch batch)
                batch.steps().forEach(step -> assertFalse(step instanceof Invalid, c.toString()));
            assertEquals(c.get("command").getAsString(), Protocol.describe(command), c.toString());
        }
    }

    @Test
    void requestsBecomeTypedCommands() {
        assertEquals(
                new Batch(
                        false,
                        List.of(
                                new WaitEvent("chat", "first round", null, 60_000),
                                new WaitEvent("sound", "demo:toast", 7L, 60_000),
                                new WaitEvent("entity_remove", "", null, 250),
                                new WaitPosition(0.5, 64, 0.5, 0.5, 60_000),
                                new WaitFor("stationary", "", false, 60_000),
                                new WaitFrame(60_000),
                                new Move("forward", 20),
                                new Target("look-at", "@e42"))),
                Protocol.parse(
                        """
                        {"v":3,"op":"batch","steps":[
                          {"op":"wait","condition":"event","type":"chat","value":"first round"},
                          {"op":"wait","condition":"event","type":"sound","value":"demo:toast","since":"7"},
                          {"op":"wait","condition":"event","type":"entity_remove","timeout":"250"},
                          {"op":"wait","condition":"position","at":["0.5","64","0.5"]},
                          {"op":"wait","condition":"stationary"},
                          {"op":"wait","condition":"frame"},
                          {"op":"move","key":"forward","ticks":20},
                          {"op":"look-at","ref":"@e42"}]}
                        """));
        assertEquals(
                new StartRecording("/tmp/a.mp4", 30, false),
                parse("{'v':3,'op':'record','action':'start','path':'/tmp/a.mp4','fps':'30'}"));
        assertEquals(new Events(-1, true), parse("{'v':3,'op':'events','clear':true}"));
        assertEquals(new Events(12, false), parse("{'v':3,'op':'events','since':'12'}"));
        assertEquals(
                new SetOption("perspective", "third_person_back"),
                parse("{'v':3,'op':'options','name':'perspective','value':'third_person_back'}"));
        assertEquals(
                "wait event chat hi --since 4 --timeout 10",
                Protocol.describe(new WaitEvent("chat", "hi", 4L, 10)));
    }

    @Test
    void gameRulesFailWithTheClientMessages() {
        String[][] cases = {
            {"IllegalArgumentException: Expected 1 to 9", "{'v':3,'op':'slot','slot':'10'}"},
            {
                "IllegalArgumentException: Expected 1 to 400",
                "{'v':3,'op':'wait','condition':'ticks','ticks':'401'}"
            },
            {"IllegalArgumentException: Expected 1 to 65535", "{'v':3,'op':'connect','port':'0'}"},
            {
                "IllegalArgumentException: Expected finite yaw and pitch in [-90,90]",
                "{'v':3,'op':'look','yaw':'0','pitch':'91'}"
            },
            {
                "IllegalArgumentException: Expected look-at X Y Z or look-at @ref",
                "{'v':3,'op':'look-at','at':['1','NaN','3']}"
            },
            {
                "IllegalArgumentException: Negative radius",
                "{'v':3,'op':'wait','condition':'position','at':['0','0','0'],'radius':'-1'}"
            },
            {
                "IllegalArgumentException: Negative event cursor",
                "{'v':3,'op':'events','since':'-1'}"
            },
            {"NumberFormatException: For input string: \"x\"", "{'v':3,'op':'slot','slot':'x'}"},
            {"IllegalArgumentException: Unknown action", "{'v':3,'op':'fly'}"},
            {
                "IllegalArgumentException: Expected options or options NAME VALUE",
                "{'v':3,'op':'options','name':'fov'}"
            },
            {
                "IllegalArgumentException: Unknown wait condition: rain",
                "{'v':3,'op':'wait','condition':'rain'}"
            },
            {"IllegalArgumentException: Unsupported protocol version 2", "{'v':2,'op':'use'}"},
            {
                "IllegalArgumentException: Expected 1 to 60000",
                "{'v':3,'op':'wait','condition':'frame','timeout':'60001'}"
            },
            {
                "IllegalArgumentException: wait ready does not accept --gone",
                "{'v':3,'op':'wait','condition':'ready','gone':true}"
            },
            {
                "IllegalArgumentException: Unknown event type: rain",
                "{'v':3,'op':'wait','condition':'event','type':'rain'}"
            },
            {
                "IllegalArgumentException: Expected wait event chat VALUE",
                "{'v':3,'op':'wait','condition':'event','type':'chat'}"
            },
            {
                "IllegalArgumentException: wait event pack takes no value",
                "{'v':3,'op':'wait','condition':'event','type':'pack','value':'x'}"
            },
            {
                "IllegalArgumentException: Expected a ref such as @e1, @b1, @w1 or @s1: @x1",
                "{'v':3,'op':'inspect','ref':'@x1'}"
            },
            {
                "IllegalArgumentException: Expected a ref such as @e1, @b1, @w1 or @s1: @s0",
                "{'v':3,'op':'inspect','ref':'@s0'}"
            },
            {"IllegalArgumentException: Expected X Y Z", "{'v':3,'op':'inspect'}"},
            {"IllegalArgumentException: Unsupported protocol version 0", "{'op':'use'}"},
            {"IllegalArgumentException: Expected a typed request", "['slot','3']"},
        };
        for (String[] c : cases) {
            var error = assertThrows(RuntimeException.class, () -> parse(c[1]), c[1]);
            assertEquals("java.lang." + c[0], error.toString(), c[1]);
        }
    }

    /** Earlier steps still run when a later one is invalid. */
    @Test
    void invalidBatchStepsFailInPlace() {
        String line =
                "{'v':3,'op':'batch','steps':[{'op':'use'},{'op':'slot','slot':'0'},"
                        + "{'op':'batch','steps':[]},['use']]}";
        var batch = assertInstanceOf(Batch.class, parse(line));
        assertFalse(batch.keepGoing());
        assertEquals(new Use(), batch.steps().get(0));
        String[] errors = {
            "java.lang.IllegalArgumentException: Expected 1 to 9",
            "java.lang.IllegalArgumentException: Unknown action",
            "java.lang.IllegalArgumentException: Expected a typed request"
        };
        for (int i = 0; i < errors.length; i++)
            assertEquals(
                    errors[i],
                    assertInstanceOf(Invalid.class, batch.steps().get(i + 1)).error().toString());
    }

    /** Single quotes stand for double quotes. */
    private static Command parse(String json) {
        return Protocol.parse(json.replace('\'', '"'));
    }
}
