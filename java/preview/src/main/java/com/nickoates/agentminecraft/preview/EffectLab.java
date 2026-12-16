package com.nickoates.agentminecraft.preview;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.mojang.blaze3d.framegraph.FrameGraphBuilder;
import com.mojang.blaze3d.pipeline.PipelineCache;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.resource.CrossFrameResourcePool;
import com.mojang.blaze3d.resource.GraphicsResourceAllocator;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.commands.RenderPass;
import com.mojang.renderpearl.api.device.GpuBackend;
import com.mojang.renderpearl.api.device.GpuDebugOptions;
import com.mojang.renderpearl.api.textures.FilterMode;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;
import com.mojang.renderpearl.backend.opengl.GlBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.serialization.JsonOps;
import java.io.Reader;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import net.minecraft.SharedConstants;
import net.minecraft.client.Screenshot;
import net.minecraft.client.renderer.GlobalSettingsUniform;
import net.minecraft.client.renderer.LevelTargetBundle;
import net.minecraft.client.renderer.PostChain;
import net.minecraft.client.renderer.PostChainConfig;
import net.minecraft.client.renderer.Projection;
import net.minecraft.client.renderer.ProjectionMatrixBuffer;
import net.minecraft.client.renderer.RenderPassLayouts;
import net.minecraft.client.renderer.ShaderManager;
import net.minecraft.client.renderer.block.dispatch.BlockStateModelDispatcher;
import net.minecraft.client.renderer.item.ClientItem;
import net.minecraft.client.renderer.pipeline.RenderPipelines;
import net.minecraft.client.resources.metadata.animation.AnimationMetadataSection;
import net.minecraft.client.resources.model.cuboid.CuboidModel;
import net.minecraft.client.resources.sounds.SoundEventRegistration;
import net.minecraft.client.resources.sounds.SoundEventRegistrationSerializer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.packs.PackLocationInfo;
import net.minecraft.server.packs.PackType;
import net.minecraft.server.packs.PathPackResources;
import net.minecraft.server.packs.metadata.pack.PackMetadataSection;
import net.minecraft.server.packs.repository.PackSource;
import net.minecraft.server.packs.resources.MultiPackResourceManager;
import net.minecraft.world.phys.Vec3;

/**
 * Isolated worker for the official 26.4 resource codecs, render backend and PostChain. Never starts
 * Minecraft. All outputs are in a per-command scratch directory. Cross-file pack checks run in the
 * Go CLI, which reads {@code sound-events.txt} from that directory.
 */
public final class EffectLab {
    static int failures;

    private static Path packRoot(String value) throws Exception {
        Path path = Path.of(value);
        return Files.isDirectory(path) ? path : FileSystems.newFileSystem(path).getPath("/");
    }

    // The Go CLI reads this stack trace from worker.log as the failure report. Logging may not be
    // configured, or may itself be what failed, and the process halts right after.
    @SuppressWarnings("CatchAndPrintStackTrace")
    public static void main(String[] args) {
        int code = 1;
        try {
            run(args);
            code = failures == 0 ? 0 : 1;
        } catch (Throwable e) {
            e.printStackTrace();
        }
        System.out.flush();
        System.err.flush();
        // Client bootstrap installs shutdown hooks for a game that never started.
        Runtime.getRuntime().halt(code);
    }

    static void run(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        boolean check = args[3].equals("check");
        List<String> requested = check ? List.of() : entries(args[3]);
        // Before anything that needs a pack or GPU, so the Go check has it even if they fail.
        if (check) soundEvents(Path.of(SOUND_EVENTS));
        List<net.minecraft.server.packs.PackResources> packs = new ArrayList<>();
        packs.add(pack("vanilla", packRoot(args[1])));
        Path overlay = args[2].equals("-") ? null : packRoot(args[2]);
        if (overlay != null) packs.add(pack("preview", overlay));
        MultiPackResourceManager resources =
                new MultiPackResourceManager(PackType.CLIENT_RESOURCES, packs);
        if (check)
            checkData(
                    resources,
                    packs.getLast(),
                    overlay,
                    packs.getLast().getNamespaces(PackType.CLIENT_RESOURCES));
        Set<String> ids = new LinkedHashSet<>();
        if (check) {
            resources
                    .listResources("post_effect", k -> k.getPath().endsWith(".json"))
                    .forEach((id, res) -> {
                        if (res.sourcePackId().equals("preview"))
                            ids.add(
                                    id.getNamespace()
                                            + ":"
                                            + id.getPath()
                                                    .substring(12, id.getPath().length() - 5));
                    });
        } else ids.addAll(requested);
        RenderSystem.initRenderThread();
        RenderSystem.initBackendSystem();
        GpuBackend backend = args[0].equals("vulkan") ? new VulkanBackend() : new GlBackend();
        backend.loadLibrary();
        long hidden = 0x8L;
        long window = backend.createWindow("effect lab", 64, 64, hidden);
        var device =
                backend.createDevice(
                        "effect lab", 1, new GpuDebugOptions(2, true, false, false, true, true));
        // The surface is never presented. Creating it is what makes the OpenGL context current. It
        // stays open until the process halts.
        device.createSurface(window, () -> false, false);
        RenderSystem.initRenderer(device);
        System.out.println("device: " + device.getDeviceInfo());

        var load =
                ShaderManager.class.getDeclaredMethod(
                        "loadConfigs", net.minecraft.server.packs.resources.ResourceManager.class);
        load.setAccessible(true);
        ShaderManager.Configs configs = (ShaderManager.Configs) load.invoke(null, resources);
        RenderSystem.setFallbackPipelineCache(
                new PipelineCache(RenderSystem.getPipelineBuilder(), configs));

        Projection projection = new Projection();
        projection.setupOrtho(0.1F, 1000.0F, 1.0F, 1.0F, false);
        ProjectionMatrixBuffer projectionBuffer = new ProjectionMatrixBuffer("post");
        Map<String, PostChain> chains = new TreeMap<>();
        for (String name : ids) {
            Identifier id = Identifier.parse(name);
            try {
                PostChainConfig config = configs.postChains().get(id);
                if (config == null)
                    throw new IllegalArgumentException("Missing or invalid post effect " + id);
                chains.put(
                        name,
                        PostChain.load(
                                config,
                                null,
                                LevelTargetBundle.MAIN_TARGETS,
                                id,
                                projection,
                                projectionBuffer));
            } catch (Exception e) {
                fail(id + ": " + e);
            }
        }
        if (failures > 0) return;
        if (!check) render(chains, requested, args);
        Map<String, Object> info = new java.util.LinkedHashMap<>();
        info.put("backend", args[0]);
        info.put("effects", ids);
        if (check) {
            info.put("items", items);
            info.put("models", models);
            // Cross-file warnings and counts come from the Go check.
            info.put("warnings", List.of());
        }
        Files.writeString(Path.of("info.json"), new Gson().toJson(info));
    }

    private static int items, models;

    static final String SOUND_EVENTS = "sound-events.txt";

    /**
     * Writes the built-in sound event IDs, one per line and sorted. They live in the client's
     * registry rather than in any file the Go check can read.
     */
    static void soundEvents(Path file) throws java.io.IOException {
        Set<String> ids = new java.util.TreeSet<>();
        BuiltInRegistries.SOUND_EVENT.keySet().forEach(id -> ids.add(id.toString()));
        Path partial = file.resolveSibling(file.getFileName() + ".partial");
        Files.writeString(partial, String.join("\n", ids) + "\n");
        Files.move(
                partial,
                file,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE);
    }

    static PathPackResources pack(String id, Path path) {
        return new PathPackResources(
                new PackLocationInfo(
                        id, Component.literal(id), PackSource.DEFAULT, Optional.empty()),
                path);
    }

    /**
     * Parses metadata, item definitions, models, blockstates, animations and sounds with the codecs
     * the client uses. What the files point at is checked by the Go CLI.
     */
    static void checkData(
            MultiPackResourceManager resources,
            net.minecraft.server.packs.PackResources overlay,
            Path pack,
            Set<String> namespaces)
            throws Exception {
        JsonElement meta =
                JsonParser.parseString(Files.readString(pack.resolve("pack.mcmeta")))
                        .getAsJsonObject()
                        .get("pack");
        var section =
                PackMetadataSection.CLIENT_TYPE.codec().parse(JsonOps.INSTANCE, meta).getOrThrow();
        System.out.println("pack formats " + section.supportedFormats());
        var ours = SharedConstants.getCurrentVersion().packVersion(PackType.CLIENT_RESOURCES);
        if (!section.supportedFormats().isValueInRange(ours)) fail("pack does not support " + ours);

        net.minecraft.client.ClientBootstrap.bootstrap();
        codec(
                overlay,
                "items",
                ".json",
                (id, json) -> {
                    ClientItem.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow();
                    items++;
                });
        codec(
                overlay,
                "models",
                ".json",
                (id, json) -> {
                    CuboidModel.fromStream(new java.io.StringReader(json.toString()));
                    models++;
                });
        codec(
                overlay,
                "blockstates",
                ".json",
                (id, json) ->
                        BlockStateModelDispatcher.CODEC.parse(JsonOps.INSTANCE, json).getOrThrow());
        codec(
                overlay,
                "textures",
                ".png.mcmeta",
                (id, json) -> {
                    if (json.getAsJsonObject().has("animation"))
                        AnimationMetadataSection.CODEC
                                .parse(JsonOps.INSTANCE, json.getAsJsonObject().get("animation"))
                                .getOrThrow();
                });
        Gson sounds =
                new GsonBuilder()
                        .registerTypeAdapter(
                                SoundEventRegistration.class,
                                new SoundEventRegistrationSerializer())
                        .create();
        for (String ns : namespaces) {
            var file = resources.getResource(Identifier.fromNamespaceAndPath(ns, "sounds.json"));
            if (file.isEmpty() || !file.get().sourcePackId().equals("preview")) continue;
            try (Reader reader = file.get().openAsReader()) {
                for (var e : JsonParser.parseReader(reader).getAsJsonObject().entrySet()) {
                    try {
                        var _ = sounds.fromJson(e.getValue(), SoundEventRegistration.class);
                    } catch (RuntimeException x) {
                        fail(ns + ":sounds.json " + e.getKey() + ": " + x.getMessage());
                    }
                }
            } catch (Exception e) {
                // The Go check reports unreadable files.
            }
        }
    }

    interface Parse {
        void accept(Identifier id, JsonElement json) throws Exception;
    }

    /**
     * Runs a client codec over each of the pack's own files in a folder. Lists the pack directly,
     * as the resource manager hides {@code .mcmeta} files.
     */
    static void codec(
            net.minecraft.server.packs.PackResources pack,
            String folder,
            String suffix,
            Parse parse) {
        Map<String, net.minecraft.server.packs.resources.IoSupplier<java.io.InputStream>> found =
                new TreeMap<>();
        for (String ns : pack.getNamespaces(PackType.CLIENT_RESOURCES))
            pack.listResources(
                    PackType.CLIENT_RESOURCES,
                    ns,
                    folder,
                    (id, supplier) -> {
                        if (id.getPath().endsWith(suffix)) found.put(id.toString(), supplier);
                    });
        found.forEach((id, supplier) -> {
            try (var in = supplier.get()) {
                parse.accept(
                        Identifier.parse(id),
                        JsonParser.parseString(
                                new String(
                                        in.readAllBytes(),
                                        java.nio.charset.StandardCharsets.UTF_8)));
            } catch (Exception e) {
                fail(id + ": " + e.getMessage());
            }
        });
    }

    /**
     * The entries of a comma-separated worker argument. As with {@link String#split(String)},
     * trailing empty entries are ignored.
     */
    static List<String> entries(String value) {
        return List.of(value.split(","));
    }

    static void fail(String message) {
        failures++;
        System.out.println("FAILED " + message);
    }

    /** Applies the requested chains in order, repeats included, and writes each wanted tick. */
    static void render(Map<String, PostChain> chains, List<String> requested, String[] args)
            throws Exception {
        int w = Integer.parseInt(args[4]), h = Integer.parseInt(args[5]);
        int start = Integer.parseInt(args[7]), swap = Integer.parseInt(args[8]);
        Scene initial = Scene.load(Path.of("."), "input", w, h);
        Scene changed = swap < 0 ? null : Scene.load(Path.of("."), "changed", w, h);
        TextureTarget main =
                new TextureTarget("main", w, h, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT);
        GlobalSettingsUniform globals = new GlobalSettingsUniform();
        CrossFrameResourcePool pool = new CrossFrameResourcePool(3);
        List<PostChain> active = new ArrayList<>();
        for (String name : requested) active.add(chains.get(name));
        int frame = 0;
        for (String wanted : entries(args[6])) {
            int until = Integer.parseInt(wanted);
            // Preserve persistent shader state across time, sampling twice per game tick.
            for (; frame <= 2 * until; frame++) {
                (changed != null && frame >= 2 * swap ? changed : initial).drawTo(main);
                double time = start + frame * 0.5;
                globals.update(
                        w,
                        h,
                        0.5,
                        (long) time,
                        (float) (time - Math.floor(time)),
                        5,
                        new Vec3(0, 64, 0),
                        false);
                for (PostChain chain : active) process(chain, main, pool);
                pool.endFrame();
                RenderSystem.getDevice().createCommandEncoder().submit();
            }
            Path file = Path.of(wanted + ".png");
            boolean[] done = {false};
            Screenshot.takeScreenshot(
                    main,
                    image -> {
                        try (image) {
                            image.writeToFile(file);
                        } catch (Exception e) {
                            fail(file + ": " + e);
                        }
                        done[0] = true;
                    });
            for (int i = 0; i < 500 && !done[0]; i++) {
                RenderSystem.getDevice().createCommandEncoder().submit();
                RenderSystem.executePendingTasks();
                Thread.sleep(2);
            }
            if (!done[0]) throw new IllegalStateException("No picture for " + file);
        }
    }

    /**
     * Runs one chain over the main target in its own frame graph, as the deprecated {@code
     * PostChain.process} does.
     */
    private static void process(
            PostChain chain, RenderTarget main, GraphicsResourceAllocator allocator) {
        FrameGraphBuilder frame = new FrameGraphBuilder();
        PostChain.TargetBundle targets =
                PostChain.TargetBundle.of(
                        PostChain.MAIN_TARGET_ID, frame.importExternal("main", main));
        chain.addToFrame(frame, main.width, main.height, targets);
        frame.execute(allocator);
    }

    record Scene(GpuTexture color, GpuTexture depth, GpuTextureView depthView) {
        static Scene load(Path dir, String name, int w, int h) {
            GpuTexture color = upload(dir.resolve(name + ".rgba"), GpuFormat.RGBA8_UNORM, w, h);
            GpuTexture depth = upload(dir.resolve(name + ".depth"), GpuFormat.R32_FLOAT, w, h);
            return new Scene(color, depth, RenderSystem.getDevice().createTextureView(depth));
        }

        static GpuTexture upload(Path file, GpuFormat format, int w, int h) {
            try {
                byte[] bytes = Files.readAllBytes(file);
                if (bytes.length != w * h * 4)
                    throw new IllegalArgumentException("Unexpected scene buffer size");
                ByteBuffer buffer =
                        ByteBuffer.allocateDirect(bytes.length).order(ByteOrder.nativeOrder());
                buffer.put(bytes).flip();
                GpuTexture texture =
                        RenderSystem.getDevice()
                                .createTexture(
                                        file.getFileName().toString(), 15, format, w, h, 1, 1);
                RenderSystem.getDevice()
                        .createCommandEncoder()
                        .writeToTexture(texture, buffer, 0, 0, 0, 0, w, h);
                return texture;
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }

        /**
         * Depth goes in through the client's own integrate_depth pass, the one that merges the held
         * item.
         */
        void drawTo(TextureTarget main) {
            var encoder = RenderSystem.getDevice().createCommandEncoder();
            encoder.copyTextureToTexture(
                    color, main.getColorTexture(), 0, 0, 0, 0, 0, main.width, main.height);
            encoder.clearDepthTexture(main.getDepthTexture(), 0.0);
            try (RenderPass pass =
                    encoder.createRenderPass(
                            () -> "scene depth",
                            RenderPassLayouts.DEPTH_ONLY,
                            main.getDepthTextureView())) {
                pass.setUniform(
                        "InSampler",
                        depthView,
                        RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST));
                pass.setPipeline(
                        RenderSystem.getCompiledPipeline(
                                RenderPipelines.INTEGRATE_DEPTH, pass.activeSubpass()));
                pass.draw(3, 1, 0, 0);
            }
        }
    }
}
