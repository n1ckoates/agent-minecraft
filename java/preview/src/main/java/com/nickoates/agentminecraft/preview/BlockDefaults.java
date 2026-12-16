package com.nickoates.agentminecraft.preview;

import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.StringJoiner;

/** Build-time only. A 26.4 palette can omit the properties of a default state. */
public final class BlockDefaults {
    public static void main(String[] args) throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Path path = Path.of(args[0]);
        Files.createDirectories(path.getParent());
        try (var out = Files.newBufferedWriter(path)) {
            for (var block : BuiltInRegistries.BLOCK) {
                var state = block.defaultBlockState();
                if (state.getProperties().isEmpty()) continue;
                var entries = new StringJoiner(",");
                for (var prop : state.getProperties()) entries.add(pair(prop, state));
                out.write(BuiltInRegistries.BLOCK.getKey(block).getPath() + "=" + entries + "\n");
            }
        }
    }

    private static <T extends Comparable<T>> String pair(Property<T> prop, BlockState state) {
        return prop.getName() + "=" + prop.getName(state.getValue(prop));
    }
}
