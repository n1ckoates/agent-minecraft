package com.nickoates.agentminecraft.preview;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

/** Small made-up vanilla and pack folders; no game files needed. */
class PackCheckTest {
    @TempDir Path dir;

    /** Two folders layered like the client: pack over vanilla. */
    record Dirs(Path vanilla, Path pack) implements PackCheck.Source {
        private Path at(Path root, String id) {
            String[] p = id.split(":", 2);
            return root.resolve("assets/" + p[0] + "/" + p[1]);
        }

        @Override
        public byte[] read(String id) throws IOException {
            for (Path root : List.of(pack, vanilla)) if (Files.isRegularFile(at(root, id))) return Files.readAllBytes(at(root, id));
            return null;
        }

        @Override
        public boolean inPack(String id) {
            return Files.isRegularFile(at(pack, id));
        }

        @Override
        public Collection<String> list(String folder, String suffix, boolean packOnly) throws IOException {
            Set<String> found = new TreeSet<>();
            for (Path root : packOnly ? List.of(pack) : List.of(pack, vanilla)) {
                Path assets = root.resolve("assets");
                if (!Files.isDirectory(assets)) continue;
                try (Stream<Path> files = Files.walk(assets)) {
                    files.filter(Files::isRegularFile).forEach(f -> {
                        Path rel = assets.relativize(f);
                        if (rel.getNameCount() < 3 || !rel.getName(1).toString().equals(folder)) return;
                        String path = rel.subpath(1, rel.getNameCount()).toString().replace('\\', '/');
                        if (path.endsWith(suffix)) found.add(rel.getName(0) + ":" + path);
                    });
                }
            }
            return found;
        }

        @Override
        public Collection<String> namespaces() {
            try (Stream<Path> s = Files.list(pack.resolve("assets"))) {
                return s.map(p -> p.getFileName().toString()).toList();
            } catch (IOException e) {
                return List.of();
            }
        }
    }

    private void put(String layer, String path, String text) throws IOException {
        Path file = dir.resolve(layer + "/assets/" + path);
        Files.createDirectories(file.getParent());
        Files.writeString(file, text.replace('\'', '"'));
    }

    private void png(String layer, String path, int w, int h) throws IOException {
        Path file = dir.resolve(layer + "/assets/" + path);
        Files.createDirectories(file.getParent());
        ImageIO.write(new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB), "png", file.toFile());
    }

    private PackCheck check() throws IOException {
        Files.createDirectories(dir.resolve("pack/assets"));
        Files.createDirectories(dir.resolve("vanilla/assets"));
        return new PackCheck(new Dirs(dir.resolve("vanilla"), dir.resolve("pack")), null).run();
    }

    private static void has(Collection<String> messages, String... parts) {
        for (String m : messages) if (Arrays.stream(parts).allMatch(m::contains)) return;
        fail("No message with " + List.of(parts) + " in " + messages);
    }

    private static final String CUBE =
            "'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{'north':{'texture':'#sheet'},'south':{'texture':'sheet'}}}]";

    @BeforeEach
    void vanilla() throws IOException {
        put("vanilla", "minecraft/models/item/generated.json", "{'parent':'builtin/generated'}");
        put("vanilla", "minecraft/models/block/cube_all.json",
                "{'textures':{'particle':'#all'},'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{'up':{'texture':'#all'}}}]}");
        put("vanilla", "minecraft/models/block/stone.json", "{'parent':'block/cube_all','textures':{'all':'block/stone'}}");
        put("vanilla", "minecraft/items/stone.json", "{'model':{'type':'model','model':'block/stone'}}");
        png("vanilla", "minecraft/textures/block/stone.png", 16, 16);
        png("pack", "t/textures/item/sheet.png", 16, 16);
    }

    @Test
    void cleanPackPasses() throws IOException {
        put("pack", "t/items/mask.json", "{'model':{'type':'minecraft:model','model':'t:item/mask'}}");
        put("pack", "t/models/item/mask.json", "{'textures':{'sheet':'t:item/sheet','particle':'#sheet'}," + CUBE + "}");
        put("pack", "t/items/flat.json", "{'model':{'type':'model','model':'t:item/flat'}}");
        put("pack", "t/models/item/flat.json", "{'parent':'item/generated','textures':{'layer0':'t:item/sheet'}}");
        PackCheck c = check();
        assertEquals(Set.of(), c.failures);
        assertEquals(Set.of(), c.warnings);
        assertEquals(2, c.counts.get("items"));
    }

    @Test
    void undefinedFaceAliasInUsedModelFails() throws IOException {
        put("pack", "t/items/mask.json", "{'model':{'type':'model','model':'t:item/mask'}}");
        put("pack", "t/models/item/mask.json",
                "{'textures':{'sheet':'t:item/sheet'},'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':"
                        + "{'north':{'texture':'#sheet'},'south':{'texture':'#missing_sheet'}}}]}");
        PackCheck c = check();
        has(c.failures, "t:item/mask", "south face", "#missing_sheet", "not defined", "items/t:mask");
    }

    @Test
    void templatesWithOpenSlotsPass() throws IOException {
        // An abstract parent leaves #sheet to its children; one child fills it, one is unused.
        put("pack", "t/models/item/template.json", "{" + CUBE + "}");
        put("pack", "t/models/item/red.json", "{'parent':'t:item/template','textures':{'sheet':'t:item/sheet'}}");
        put("pack", "t/items/red.json", "{'model':{'type':'model','model':'t:item/red'}}");
        PackCheck c = check();
        assertEquals(Set.of(), c.failures);
        assertEquals(Set.of(), c.warnings);
    }

    @Test
    void unusedLeafWithOpenSlotOnlyWarns() throws IOException {
        put("pack", "t/models/item/loose.json", "{" + CUBE + "}");
        PackCheck c = check();
        assertEquals(Set.of(), c.failures);
        has(c.warnings, "t:item/loose", "unused", "#sheet");
    }

    @Test
    void inheritedChildMissingSlotFails() throws IOException {
        put("pack", "t/models/item/template.json", "{" + CUBE + "}");
        put("pack", "t/models/item/blue.json", "{'parent':'t:item/template','textures':{'shee':'t:item/sheet'}}");
        put("pack", "t/items/blue.json", "{'model':{'type':'model','model':'t:item/blue'}}");
        PackCheck c = check();
        has(c.failures, "t:item/blue", "#sheet", "not defined");
        assertTrue(c.failures.stream().noneMatch(m -> m.contains("template")), c.failures.toString());
    }

    @Test
    void aliasChainsAndCyclesResolve() throws IOException {
        put("pack", "t/items/a.json", "{'model':{'type':'model','model':'t:item/a'}}");
        put("pack", "t/models/item/a.json", "{'textures':{'sheet':'#mid','mid':'#base','base':'t:item/sheet'}," + CUBE + "}");
        put("pack", "t/items/b.json", "{'model':{'type':'model','model':'t:item/b'}}");
        put("pack", "t/models/item/b.json", "{'textures':{'sheet':'#mid','mid':'#sheet'}," + CUBE + "}");
        put("pack", "t/items/c.json", "{'model':{'type':'model','model':'t:item/c'}}");
        put("pack", "t/models/item/c.json", "{'textures':{'sheet':{'sprite':'t:item/nope'}}," + CUBE + "}");
        PackCheck c = check();
        assertTrue(c.failures.stream().noneMatch(m -> m.contains("t:item/a ")), c.failures.toString());
        has(c.failures, "t:item/b", "alias cycle");
        has(c.failures, "t:item/c", "missing texture t:item/nope");
    }

    @Test
    void parentsMustExistAndNotLoop() throws IOException {
        put("pack", "t/models/item/orphan.json", "{'parent':'t:item/gone'}");
        put("pack", "t/models/item/x.json", "{'parent':'t:item/y'}");
        put("pack", "t/models/item/y.json", "{'parent':'t:item/x'}");
        PackCheck c = check();
        has(c.failures, "t:item/orphan", "missing parent t:item/gone");
        has(c.failures, "parent cycle t:item/x -> t:item/y -> t:item/x");
        assertEquals(1, c.failures.stream().filter(m -> m.contains("cycle")).count(), c.failures.toString());
    }

    @Test
    void generatedLayersResolve() throws IOException {
        put("pack", "t/items/flat.json", "{'model':{'type':'model','model':'t:item/flat'}}");
        put("pack", "t/models/item/flat.json", "{'parent':'item/generated','textures':{'layer0':'#paint'}}");
        PackCheck c = check();
        has(c.failures, "t:item/flat", "generated layer", "#layer0", "undefined #paint");
    }

    @Test
    void replacedVanillaModelIsReachedThroughVanillaItem() throws IOException {
        put("pack", "minecraft/models/block/stone.json", "{'parent':'block/cube_all','textures':{'al':'block/stone'}}");
        PackCheck c = check();
        has(c.failures, "minecraft:block/stone", "#all", "items/minecraft:stone");
    }

    @Test
    void replacedVanillaTemplateIsNotAnOrphan() throws IOException {
        put("pack", "minecraft/models/block/cube_all.json",
                "{'elements':[{'from':[0,0,0],'to':[16,16,16],'faces':{'up':{'texture':'#all'}}}]}");
        PackCheck c = check();
        assertEquals(Set.of(), c.failures);
        assertEquals(Set.of(), c.warnings);
    }

    @Test
    void itemAndSpecialReferences() throws IOException {
        put("pack", "t/items/chest.json",
                "{'model':{'type':'special','base':'t:item/base','model':{'type':'chest','texture':'normal'}}}");
        put("pack", "t/items/pick.json",
                "{'model':{'type':'select','property':'display_context','cases':[{'when':'gui','model':{'type':'model','model':'t:item/gone'}}],"
                        + "'fallback':{'type':'model','model':'block/stone'}}}");
        PackCheck c = check();
        has(c.failures, "items/t:chest", "missing model t:item/base");
        has(c.failures, "items/t:pick", "missing model t:item/gone");
    }

    @Test
    void blockstates() throws IOException {
        put("pack", "t/blockstates/good.json",
                "{'variants':{'':[{'model':'block/stone'},{'model':'block/stone','y':90}]}}");
        put("pack", "t/blockstates/gone.json", "{'multipart':[{'apply':{'model':'t:block/gone'}}]}");
        put("pack", "t/blockstates/shape.json", "{'variants':{'':{'modle':'block/stone'}}}");
        put("pack", "t/blockstates/empty.json", "{}");
        PackCheck c = check();
        has(c.failures, "blockstates/t:gone", "missing model t:block/gone");
        has(c.failures, "blockstates/t:shape", "needs a 'model'");
        has(c.failures, "blockstates/t:empty", "variants");
        assertTrue(c.failures.stream().noneMatch(m -> m.contains("t:good")), c.failures.toString());
    }

    @Test
    void sounds() throws IOException {
        Files.createDirectories(dir.resolve("pack/assets/t/sounds"));
        Files.write(dir.resolve("pack/assets/t/sounds/a.ogg"), new byte[] {1});
        put("pack", "t/sounds.json",
                "{'ok':{'sounds':['t:a',{'name':'t:a','volume':0.5,'preload':true},{'name':'t:ok','type':'event'},"
                        + "{'name':'minecraft:ambient/cave/cave1'}]},"
                        + "'gone':{'sounds':['t:missing']},"
                        + "'badtype':{'sounds':[{'name':'t:a','type':'sound'}]},"
                        + "'noname':{'sounds':[{'volume':1}]},"
                        + "'event':{'sounds':[{'name':'t:nope','type':'event'}]},"
                        + "'shape':{'sounds':'t:a','replace':'yes'}}");
        PackCheck c = check();
        has(c.failures, "gone", "missing sound file t:sounds/missing.ogg");
        has(c.failures, "badtype", "\"sound\"");
        has(c.failures, "noname", "'name'");
        has(c.failures, "event", "missing sound event t:nope");
        has(c.failures, "shape", "'sounds' must be a list");
        has(c.failures, "shape", "'replace'");
        assertTrue(c.failures.stream().noneMatch(m -> m.contains(" ok")), c.failures.toString());
        has(c.warnings, "not verified", "minecraft:ambient/cave/cave1");
        assertEquals(6, c.counts.get("sound events"));
    }

    @Test
    void invalidSoundsJson() throws IOException {
        put("pack", "t/sounds.json", "{'a':");
        has(check().failures, "t:sounds.json");
    }

    @Test
    void animationMetadata() throws IOException {
        png("pack", "t/textures/a.png", 16, 64);
        put("pack", "t/textures/a.png.mcmeta", "{'animation':{'frametime':2,'frames':[0,{'index':3,'time':5}]}}");
        png("pack", "t/textures/b.png", 16, 40);
        put("pack", "t/textures/b.png.mcmeta", "{'animation':{}}");
        png("pack", "t/textures/c.png", 16, 64);
        put("pack", "t/textures/c.png.mcmeta", "{'animation':{'frames':[4,{'time':2}],'frametime':0}}");
        png("pack", "t/textures/d.png", 32, 16);
        put("pack", "t/textures/d.png.mcmeta", "{'animation':{'width':16,'frames':[1]}}");
        put("pack", "t/textures/e.png.mcmeta", "{'animation':{}}");
        png("pack", "t/textures/f.png", 16, 16);
        put("pack", "t/textures/f.png.mcmeta", "{'animation':");
        PackCheck c = check();
        assertTrue(c.failures.stream().noneMatch(m -> m.contains("textures/t:a.") || m.contains("textures/t:d.")), c.failures.toString());
        has(c.failures, "t:b.png.mcmeta", "16x40", "16x16");
        has(c.failures, "t:c.png.mcmeta", "'frametime'");
        assertTrue(c.failures.stream().noneMatch(m -> m.contains("t:c.png.mcmeta: frame")));
        has(c.warnings, "t:e.png.mcmeta", "no matching texture");
        has(c.failures, "t:f.png.mcmeta");
        // Index errors appear once the shape is valid.
        assertEquals(
                List.of("frame 0 index 4 is outside 0..3", "frame 1 needs an integer index"),
                PackCheck.animation(com.google.gson.JsonParser.parseString("{\"frames\":[4,{\"time\":2}]}"), 16, 64));
    }

    @Test
    void pngSize() {
        assertNull(PackCheck.pngSize(new byte[30]));
    }
}
