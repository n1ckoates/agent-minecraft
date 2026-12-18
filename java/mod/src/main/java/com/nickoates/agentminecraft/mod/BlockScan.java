package com.nickoates.agentminecraft.mod;

import com.google.gson.JsonObject;
import com.nickoates.agentminecraft.Protocol.Scan;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.arguments.blocks.BlockStateParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;

final class BlockScan {
    private BlockScan() {}

    static JsonObject read(Minecraft mc, Scan scan) {
        var level = mc.level;
        if (level == null || mc.player == null)
            throw new IllegalStateException("Join a world before scanning");
        var filter = scan.id().isEmpty() ? null : Identifier.parse(scan.id());
        if (filter != null && !BuiltInRegistries.BLOCK.containsKey(filter))
            throw new IllegalArgumentException("Unknown block " + scan.id());
        var origin = mc.player.blockPosition();
        var bounds = scan.bounds(origin.getX(), origin.getY(), origin.getZ());
        var cell = new BlockPos.MutableBlockPos();
        return bounds.encode(
                level.getMinY(),
                level.getMaxY(),
                filter != null,
                (x, y, z) -> {
                    if (!level.getChunkSource().hasChunk(x >> 4, z >> 4)) return null;
                    return level.getBlockState(cell.set(x, y, z));
                },
                state ->
                        filter == null
                                        || filter.equals(
                                                BuiltInRegistries.BLOCK.getKey(state.getBlock()))
                                ? BlockStateParser.serialize(state)
                                : null);
    }
}
