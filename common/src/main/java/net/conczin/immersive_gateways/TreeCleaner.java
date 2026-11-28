package net.conczin.immersive_gateways;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/**
 * Removes natural trees that touch a bounding box, so a structure placed there doesn't leave floating trees.
 */
public class TreeCleaner {
    private static final int MAX_LOGS = 2048;
    private static final int NO_TREE = Integer.MAX_VALUE;

    public static void clear(ServerLevel level, BoundingBox box) {
        // Logs of all trees touching the box or its one block shell
        Set<BlockPos> logs = new HashSet<>();
        BlockPos.betweenClosedStream(box.inflatedBy(1)).forEach(pos -> {
            BlockPos log = findLog(level, pos);
            if (log != null) {
                logs.add(log);
            }
        });

        // Complete the trees, trunks and branches are connected by logs
        Deque<BlockPos> queue = new ArrayDeque<>(logs);
        while (!queue.isEmpty()) {
            BlockPos current = queue.poll();
            for (int x = -1; x <= 1; x++) {
                for (int y = -1; y <= 1; y++) {
                    for (int z = -1; z <= 1; z++) {
                        BlockPos next = current.offset(x, y, z);
                        if (distance(level, next) == 0 && logs.add(next)) {
                            queue.add(next);
                        }
                    }
                }
            }
            // Give up instead of eating a whole forest of touching trunks
            if (logs.size() > MAX_LOGS) {
                return;
            }
        }

        // Leaves store the distance to their nearest log, so following ascending distances stays within the tree
        Set<BlockPos> leaves = new HashSet<>();
        Deque<BlockPos> leafQueue = new ArrayDeque<>(logs);
        while (!leafQueue.isEmpty()) {
            BlockPos current = leafQueue.poll();
            int next = distance(level, current) + 1;
            for (Direction direction : Direction.values()) {
                BlockPos pos = current.relative(direction);
                if (distance(level, pos) == next && leaves.add(pos)) {
                    leafQueue.add(pos);
                }
            }
        }

        logs.forEach(pos -> remove(level, pos));
        leaves.forEach(pos -> remove(level, pos));
    }

    private static BlockPos findLog(ServerLevel level, BlockPos pos) {
        BlockPos current = pos.immutable();
        for (int d = distance(level, current); d != NO_TREE && d > 0; d--) {
            BlockPos next = null;
            for (Direction direction : Direction.values()) {
                BlockPos neighbor = current.relative(direction);
                if (distance(level, neighbor) == d - 1) {
                    next = neighbor;
                    break;
                }
            }
            if (next == null) {
                return null;
            }
            current = next;
        }
        return distance(level, current) == 0 ? current : null;
    }

    private static int distance(ServerLevel level, BlockPos pos) {
        if (!level.hasChunkAt(pos)) {
            return NO_TREE;
        }
        BlockState state = level.getBlockState(pos);
        if (state.is(BlockTags.LOGS)) {
            return 0;
        }
        if (state.is(BlockTags.LEAVES) && state.hasProperty(LeavesBlock.DISTANCE) && !state.getValue(LeavesBlock.PERSISTENT)) {
            return state.getValue(LeavesBlock.DISTANCE);
        }
        return NO_TREE;
    }

    private static void remove(ServerLevel level, BlockPos pos) {
        level.setBlock(pos, level.getFluidState(pos).createLegacyBlock(), Block.UPDATE_CLIENTS);
    }
}
