package dev.agentmc;

import static org.junit.jupiter.api.Assertions.*;

import com.google.gson.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.nio.file.*;
import java.util.List;

class BatchTest {
    @Test
    void bothFormsUseTheSameWireProtocol() throws Exception {
        var quoted =
                Batch.parse(
                        List.of(
                                "--bail",
                                "command /example start",
                                "wait chat first round",
                                "keydown forward",
                                "wait ticks 15",
                                "keyup forward"),
                        InputStream.nullInputStream());
        var json =
                Batch.parse(
                        List.of("--json", "--bail"),
                        new ByteArrayInputStream(
                                """
                                [["command","example","start"],["wait","chat","first round"],["keydown","forward"],["wait","ticks",15],["keyup","forward"]]
                                """
                                        .getBytes()));
        assertEquals(quoted.wire(), json.wire());
        assertTrue(json.bail());
    }

    @Test
    void outputPathsAreLocalEvenOnEarlyExit(@TempDir Path session) throws Exception {
        Path dest = session.resolve("example folder/first shot.png");
        var batch =
                Batch.parse(
                        List.of("screenshot " + dest, "slot 19", "snapshot"),
                        InputStream.nullInputStream());
        assertFalse(batch.wire().toString().contains(dest.toString()));
        Files.writeString(session.resolve("frame-2.png"), "png");
        var result =
                JsonParser.parseString(
                                """
                                {"results":[{"file":"frame-2.png","tick":32},{"tick":32,"error":"invalid slot"}]}
                                """)
                        .getAsJsonObject();
        batch.publish(result, session);
        assertEquals("png", Files.readString(dest));
        assertEquals(
                dest.toString(),
                result.getAsJsonArray("results")
                        .get(0)
                        .getAsJsonObject()
                        .get("path")
                        .getAsString());
    }

    @Test
    void invalidBatchCannotTriggerClientLifecycle() {
        for (String input :
                List.of(
                        "[]",
                        "[1]",
                        "[[]]",
                        "[[\"close\"]]",
                        "[[\"batch\"]]",
                        "[[\"connect\",\"localhost\"]]",
                        "[[\"command\",\"\"]]")) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> Batch.parse(List.of(), new ByteArrayInputStream(input.getBytes())));
        }
    }
}
