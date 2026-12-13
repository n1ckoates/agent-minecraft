package dev.agentmc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonArray;
import com.google.gson.JsonParser;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RuntimeFilesTest {
    private static JsonArray json(String text) {
        return JsonParser.parseString(text.replace('\'', '"')).getAsJsonArray();
    }

    @Test
    void rulesSelectTheOperatingSystem() {
        var mac = json("[{'action':'allow','os':{'name':'osx'}}]");
        assertTrue(RuntimeFiles.allowed(null, "osx", "arm64"));
        assertTrue(RuntimeFiles.allowed(mac, "osx", "arm64"));
        assertFalse(RuntimeFiles.allowed(mac, "linux", "arm64"));
        assertFalse(RuntimeFiles.allowed(json("[{'action':'allow','os':{'arch':'x86'}}]"), "osx", "arm64"));
        assertFalse(RuntimeFiles.allowed(
                json("[{'action':'allow'},{'action':'disallow','os':{'name':'osx'}}]"), "osx", "arm64"));
    }

    @Test
    void nativesMatchTheProcessor() {
        assertTrue(RuntimeFiles.nativeMatches("org.lwjgl:lwjgl:3:natives-macos-arm64", "arm64"));
        assertFalse(RuntimeFiles.nativeMatches("org.lwjgl:lwjgl:3:natives-macos", "arm64"));
        assertTrue(RuntimeFiles.nativeMatches("org.lwjgl:lwjgl:3:natives-macos", "x86_64"));
        assertTrue(RuntimeFiles.nativeMatches("io.netty:kqueue:4:osx-aarch_64", "arm64"));
        assertFalse(RuntimeFiles.nativeMatches("io.netty:kqueue:4:osx-x86_64", "arm64"));
        assertTrue(RuntimeFiles.nativeMatches("org.lwjgl:lwjgl:3", "arm64"));
    }

    @Test
    void jvmArgumentsDropTheClasspathAndFillPlaceholders() {
        var arguments = json("[{'rules':[{'action':'allow','os':{'name':'osx'}}],'value':['-XstartOnFirstThread']},"
                + "{'rules':[{'action':'allow','os':{'name':'windows'}}],'value':'-Xwindows'},"
                + "'-Djava.library.path=${natives_directory}/java','-cp','${classpath}']");
        assertEquals(List.of("-XstartOnFirstThread", "-Djava.library.path=/n/java"),
                RuntimeFiles.vanillaJvmArgs(arguments, Path.of("/n"), "osx", "arm64"));
        assertThrows(IllegalStateException.class,
                () -> RuntimeFiles.vanillaJvmArgs(json("['${new}']"), Path.of("/n"), "osx", "arm64"));
    }

    @Test
    void metadataCannotEscapeTheCacheOrUsePlainHttp() {
        assertEquals("a/b/c/1/c-1-x.jar", RuntimeFiles.mavenPath("a.b:c:1:x"));
        assertThrows(IllegalArgumentException.class, () -> RuntimeFiles.inside(Path.of("/cache"), "../evil"));
        assertThrows(IllegalArgumentException.class, () -> RuntimeFiles.inside(Path.of("/cache"), "/evil"));
        assertThrows(IllegalArgumentException.class,
                () -> new RuntimeFiles.Item(Path.of("/cache/a"), "http://example.invalid/a", null, -1));
    }

    @Test
    void corruptionIsDetectedByHashAndTruncationBySize(@TempDir Path directory) throws Exception {
        Path file = Files.writeString(directory.resolve("a"), "abc");
        var item = new RuntimeFiles.Item(
                file, "https://example.invalid/a", "a9993e364706816aba3e25717850c26c9cd0d89d", 3);
        assertTrue(RuntimeFiles.matches(file, item, false));
        Files.writeString(file, "abd");
        assertFalse(RuntimeFiles.matches(file, item, false));
        Files.writeString(file, "ab");
        assertFalse(RuntimeFiles.matches(file, item, true));
    }
}
