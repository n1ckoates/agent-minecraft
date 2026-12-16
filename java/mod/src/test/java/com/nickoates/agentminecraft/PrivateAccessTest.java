package com.nickoates.agentminecraft;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class PrivateAccessTest {
    @SuppressWarnings("unused")
    static class Target {
        private String label = "set";
        private String empty;
        private int count = 3;

        private static class Inner {
            private boolean flag = true;
        }

        private List<String> names() {
            return List.of("a");
        }

        private String fail() {
            throw new UnsupportedOperationException("boom");
        }
    }

    @Test
    void resolvedMembersSeparateNullStateFromAbsence() {
        PrivateAccess access = new PrivateAccess();
        var label = access.field("labels", Target.class, "label", CharSequence.class);
        var empty = access.field("labels", Target.class, "empty", String.class);
        var count = access.field("counts", Target.class, "count", int.class);
        var names = access.method("names", Target.class, "names", List.class);
        var fail = access.method("names", Target.class, "fail", String.class);
        var flag =
                access.field(
                        "inner",
                        access.nested("inner", Target.class, "Inner"),
                        "flag",
                        boolean.class);
        access.require("test");
        assertNull(access.report("test"));

        Target target = new Target();
        assertEquals("set", label.get(target));
        assertNull(empty.get(target));
        assertNull(label.get(null));
        assertEquals(3, count.get(target));
        assertEquals(List.of("a"), names.invoke(target));
        assertThrows(UnsupportedOperationException.class, () -> fail.invoke(target));
        assertEquals("flag", flag.name());
    }

    @Test
    void missingMembersAreGroupedByFeatureAndThrowOnRead() {
        PrivateAccess access = new PrivateAccess();
        var gone = access.field("labels", Target.class, "gone", String.class);
        access.field("labels", Target.class, "count", String.class);
        access.method("names", Target.class, "names", List.class, int.class);
        var orphan =
                access.field(
                        "inner",
                        access.nested("inner", Target.class, "Missing"),
                        "x",
                        Object.class);

        assertEquals(List.of("labels", "names", "inner"), List.copyOf(access.problems().keySet()));
        assertEquals(2, access.problems().get("labels").size());
        assertFalse(gone.resolved());
        assertFalse(orphan.resolved());
        IllegalStateException read =
                assertThrows(IllegalStateException.class, () -> gone.get(new Target()));
        assertTrue(read.getMessage().contains("labels"));

        String report = access.report("9.9");
        for (String line : report.split("\n")) assertTrue(line.startsWith(PrivateAccess.PREFIX));
        assertTrue(report.contains("Minecraft 9.9 lacks 4 private members"));
        assertTrue(report.contains("Target.gone: not found"));
        assertTrue(report.contains("expected java.lang.String, found int"));
        assertTrue(report.contains("Target.names(int): not found"));
        assertTrue(report.contains("Target$Missing: not found"));
        IllegalStateException thrown =
                assertThrows(IllegalStateException.class, () -> access.require("9.9"));
        assertEquals(report, thrown.getMessage());
    }
}
