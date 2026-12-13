package dev.agentmc;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.util.*;

class RecordingTest {
    @Test
    void formatsAndFrameRate() {
        assertEquals(30, Recording.parse(List.of("record", "start", "intro.mp4")).fps());
        var options =
                Recording.parse(
                        List.of("record", "start", "intro.webm", "--contact-sheet", "--fps", "60"));
        assertEquals(60, options.fps());
        assertTrue(options.sheet());
        for (String rate : List.of("0", "-1", "61", "abc"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> Recording.parse(List.of("record", "start", "intro.mp4", "--fps", rate)));
        assertThrows(
                IllegalArgumentException.class,
                () -> Recording.parse(List.of("record", "start", "intro.png")));
    }

    @Test
    void contactSheetKeepsSmallBrightChangesAndIgnoresNoise() {
        var sheet = new ContactSheet();
        var frame = new byte[320 * 180 * 3];
        sheet.accept(0, frame);
        Arrays.fill(frame, (byte) 9);
        sheet.accept(0.125, frame);
        assertEquals(1, sheet.size());
        Arrays.fill(frame, 0, frame.length / 100, (byte) 230);
        sheet.accept(0.25, frame);
        assertEquals(2, sheet.size());
        for (int i = 1; i < 25; i++) {
            Arrays.fill(frame, (byte) (i % 2 * 255));
            sheet.accept(i, frame);
        }
        assertEquals(18, sheet.size());
    }
}
