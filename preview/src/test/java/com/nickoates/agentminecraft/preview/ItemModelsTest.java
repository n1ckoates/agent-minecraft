package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.zip.*;

import javax.imageio.ImageIO;

/** Checkerboard fallbacks in item previews must be reported, not drawn silently. */
class ItemModelsTest {
    @TempDir Path dir;
    private Assets assets;

    @BeforeEach
    void pack() throws IOException {
        Path client = dir.resolve("client.jar");
        try (var zip = new ZipOutputStream(Files.newOutputStream(client))) {
            zip.putNextEntry(new ZipEntry("empty"));
        }
        Path png = dir.resolve("pack/assets/t/textures/sheet.png");
        Files.createDirectories(png.getParent());
        ImageIO.write(new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB), "png", png.toFile());
        assets = new Assets(client, dir.resolve("pack"));
    }

    @AfterEach
    void close() throws IOException {
        assets.close();
    }

    private void model(String name, String textures, String face) throws IOException {
        Path file = dir.resolve("pack/assets/t/models/" + name + ".json");
        Files.createDirectories(file.getParent());
        Files.writeString(
                file,
                ("{'textures':{" + textures + "},'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{'north':{'texture':'"
                                + face + "'}}}]}")
                        .replace('\'', '"'));
    }

    @Test
    void resolvedModelHasNoWarnings() throws IOException {
        model("ok", "'sheet':'t:sheet'", "#sheet");
        ItemModels models = new ItemModels(assets);
        models.raw("t:ok");
        assertTrue(models.warnings.isEmpty(), models.warnings.toString());
    }

    @Test
    void undefinedAliasWarns() throws IOException {
        model("alias", "'sheet':'t:sheet'", "#missing_sheet");
        ItemModels models = new ItemModels(assets);
        var layer = models.raw("t:alias");
        assertEquals(ItemModels.missing().argb()[0], layer.quads().getFirst().texture().argb()[0]);
        assertEquals(1, models.warnings.size());
        assertTrue(models.warnings.iterator().next().contains("#missing_sheet"), models.warnings.toString());
        assertTrue(models.warnings.iterator().next().contains("t:alias"), models.warnings.toString());
    }

    @Test
    void missingFileAndCycleWarnOnce() throws IOException {
        model("gone", "'sheet':'t:nope'", "#sheet");
        model("loop", "'sheet':'#other','other':'#sheet'", "#sheet");
        ItemModels models = new ItemModels(assets);
        models.raw("t:gone");
        models.raw("t:gone");
        models.raw("t:loop");
        assertEquals(2, models.warnings.size(), models.warnings.toString());
        assertTrue(models.warnings.stream().anyMatch(w -> w.contains("missing texture 't:nope'")));
        assertTrue(models.warnings.stream().anyMatch(w -> w.contains("cycle")));
    }
}
