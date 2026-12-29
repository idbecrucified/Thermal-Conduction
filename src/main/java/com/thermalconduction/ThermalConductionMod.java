package com.thermalconduction;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BiomeTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

public class ThermalConductionMod implements ModInitializer {

    private static final int PLAYER_SCAN_RADIUS = 32;
    private static final int MELT_RADIUS = 2;

    // Heat ratings (higher = conducts farther or warms a wider radius)
    private static final int MAX_COPPER_HEAT = 16;
    private static final int MAX_GOLD_HEAT = 22;

    private int tickCounter = 0;

    @Override
    public void onInitialize() {
        ServerTickEvents.END_LEVEL_TICK.register(this::onLevelTick);
    }

    private void onLevelTick(ServerLevel level) {
        tickCounter++;
        if (tickCounter % 20 != 0) {
            return;
        }

        List<ServerPlayer> players = level.players();
        if (players.isEmpty()) {
            return;
        }

        RandomSource random = level.getRandom();
        Map<BlockPos, Integer> heatMap = new HashMap<>();
        Queue<BlockPos> conductionQueue = new ArrayDeque<>();
        Set<BlockPos> scannedCenters = new HashSet<>();

        for (ServerPlayer player : players) {
            BlockPos pPos = player.blockPosition();

            // 1. Lava proximity damage & radiant warmth
            applyLavaProximityEffects(level, player, pPos);

            // 2. Scan nearby blocks for heat sources, chimneys, avalanches, and melt/flood effects
            for (int dx = -PLAYER_SCAN_RADIUS; dx <= PLAYER_SCAN_RADIUS; dx += 16) {
                for (int dz = -PLAYER_SCAN_RADIUS; dz <= PLAYER_SCAN_RADIUS; dz += 16) {
                    BlockPos sectorCenter = new BlockPos(pPos.getX() + dx, pPos.getY(), pPos.getZ() + dz);
                    if (!scannedCenters.add(sectorCenter)) {
                        continue;
                    }
                    scanSector(level, random, sectorCenter, heatMap, conductionQueue);
                }
            }
        }

        // 3. Conduct heat through connected Copper and Gold blocks
        propagateHeatThroughMetals(level, heatMap, conductionQueue);

        // 4. Melt snow & ice around heated blocks and trigger runoff floods
        meltSnowAndIceAndFlood(level, random, heatMap);
    }

    private void applyLavaProximityEffects(ServerLevel level, ServerPlayer player, BlockPos playerPos) {
        boolean nearLava = false;
        for (BlockPos pos : BlockPos.betweenClosed(playerPos.offset(-3, -2, -3), playerPos.offset(3, 2, 3))) {
            if (level.getBlockState(pos).is(Blocks.LAVA)) {
                nearLava = true;
                break;
            }
        }

        if (nearLava && !player.isCreative() && !player.isSpectator()) {
            // Hurts players standing right next to or touching lava
            player.igniteForSeconds(2.0F);
            player.hurtServer(level, level.damageSources().lava(), 2.0F);
        }
    }

    private void scanSector(
            ServerLevel level,
            RandomSource random,
            BlockPos center,
            Map<BlockPos, Integer> heatMap,
            Queue<BlockPos> conductionQueue
    ) {
        BlockPos min = center.offset(-8, -12, -8);
        BlockPos max = center.offset(8, 16, 8);

        for (BlockPos pos : BlockPos.betweenClosed(min, max)) {
            BlockState state = level.getBlockState(pos);

            // A. Lava sources conduct strong heat into adjacent copper/gold and warm nearby blocks
            if (state.is(Blocks.LAVA)) {
                seedHeatNeighbors(level, pos, MAX_GOLD_HEAT, heatMap, conductionQueue);
                warmSurroundingBlocks(level, pos, 2, heatMap);
            }

            // B. Furnaces (all types), campfires, and lanterns raise local temperature
            int applianceHeat = getApplianceHeat(state);
            if (applianceHeat > 0) {
                warmSurroundingBlocks(level, pos, applianceHeat, heatMap);
                seedHeatNeighbors(level, pos, applianceHeat * 3, heatMap, conductionQueue);

                // C. Chimneys: if a lit furnace or campfire has a vertical flue/chimney above it,
                // send heat up the chimney and melt snow on roofs above the chimney top
                if (isSmokeAppliance(state)) {
                    processChimneyDraft(level, pos, heatMap);
                }
            }

            // D. Realistic natural snowmelt & flood runoff in warm biomes or during rain
            Holder<Biome> biome = level.getBiome(pos);
            boolean warmBiome = biome.value().getBaseTemperature() >= 0.85F;
            if ((warmBiome || level.isRaining()) && (state.is(Blocks.SNOW) || state.is(Blocks.SNOW_BLOCK))) {
                if (random.nextInt(18) == 0) {
                    meltAndMaybeFlood(level, random, pos.immutable(), true);
                }
            }

            // E. Snowy mountain avalanches on steep slopes
            if (biome.is(BiomeTags.IS_MOUNTAIN) && (state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.SNOW))) {
                tryTriggerAvalanche(level, random, pos.immutable());
            }
        }
    }

    private int getApplianceHeat(BlockState state) {
        boolean lit = state.hasProperty(BlockStateProperties.LIT) ? state.getValue(BlockStateProperties.LIT) : true;

        if (!lit) {
            return 0;
        }

        if (state.is(Blocks.FURNACE) || state.is(Blocks.BLAST_FURNACE) || state.is(Blocks.SMOKER)) {
            return 4;
        }
        if (state.is(Blocks.CAMPFIRE) || state.is(Blocks.SOUL_CAMPFIRE)) {
            return 4;
        }
        if (state.is(Blocks.LANTERN) || state.is(Blocks.SOUL_LANTERN)) {
            return 2;
        }
        return 0;
    }

    private boolean isSmokeAppliance(BlockState state) {
        boolean lit = state.hasProperty(BlockStateProperties.LIT) ? state.getValue(BlockStateProperties.LIT) : true;
        return lit && (
                state.is(Blocks.FURNACE)
                        || state.is(Blocks.BLAST_FURNACE)
                        || state.is(Blocks.SMOKER)
                        || state.is(Blocks.CAMPFIRE)
                        || state.is(Blocks.SOUL_CAMPFIRE)
        );
    }

    private void processChimneyDraft(ServerLevel level, BlockPos sourcePos, Map<BlockPos, Integer> heatMap) {
        // Trace upward through chimney/flue blocks
        BlockPos cursor = sourcePos.above();
        int steps = 0;
        while (steps < 16) {
            BlockState current = level.getBlockState(cursor);
            if (isChimneyMaterial(current)) {
                heatMap.merge(cursor.immutable(), 5, Math::max);
                cursor = cursor.above();
                steps++;
            } else {
                break;
            }
        }

        // If we climbed at least 2 blocks up a chimney, warm the roof area above the chimney top
        if (steps >= 2) {
            for (BlockPos roofPos : BlockPos.betweenClosed(cursor.offset(-3, -1, -3), cursor.offset(3, 3, 3))) {
                heatMap.merge(roofPos.immutable(), 4, Math::max);
            }
        }
    }

    private boolean isChimneyMaterial(BlockState state) {
        return state.is(Blocks.BRICKS)
                || state.is(Blocks.STONE_BRICKS)
                || state.is(Blocks.COBBLESTONE)
                || state.is(Blocks.COBBLED_DEEPSLATE)
                || state.is(Blocks.DEEPSLATE_BRICKS)
                || state.is(Blocks.TUFF_BRICKS)
                || state.is(Blocks.MUD_BRICKS);
    }

    private void warmSurroundingBlocks(ServerLevel level, BlockPos origin, int radius, Map<BlockPos, Integer> heatMap) {
        for (BlockPos pos : BlockPos.betweenClosed(origin.offset(-radius, -radius, -radius), origin.offset(radius, radius, radius))) {
            double dist = Math.sqrt(origin.distSqr(pos));
            int heat = Math.max(0, radius + 1 - (int) Math.round(dist));
            if (heat > 0) {
                heatMap.merge(pos.immutable(), heat, Math::max);
            }
        }
    }

    private void seedHeatNeighbors(
            ServerLevel level,
            BlockPos sourcePos,
            int initialHeat,
            Map<BlockPos, Integer> heatMap,
            Queue<BlockPos> conductionQueue
    ) {
        for (Direction dir : Direction.values()) {
            BlockPos neighbor = sourcePos.relative(dir);
            int maxMetalHeat = getMetalMaxHeat(level.getBlockState(neighbor));
            if (maxMetalHeat > 0) {
                int heat = Math.min(maxMetalHeat, initialHeat);
                if (heat > heatMap.getOrDefault(neighbor, 0)) {
                    BlockPos imm = neighbor.immutable();
                    heatMap.put(imm, heat);
                    conductionQueue.add(imm);
                }
            }
        }
    }

    private void propagateHeatThroughMetals(ServerLevel level, Map<BlockPos, Integer> heatMap, Queue<BlockPos> queue) {
        while (!queue.isEmpty()) {
            BlockPos current = queue.poll();
            int currentHeat = heatMap.getOrDefault(current, 0);
            if (currentHeat <= 1) {
                continue;
            }

            for (Direction dir : Direction.values()) {
                BlockPos next = current.relative(dir);
                int maxMetalHeat = getMetalMaxHeat(level.getBlockState(next));
                if (maxMetalHeat > 0) {
                    int nextHeat = Math.min(maxMetalHeat, currentHeat - 1);
                    if (nextHeat > heatMap.getOrDefault(next, 0)) {
                        BlockPos imm = next.immutable();
                        heatMap.put(imm, nextHeat);
                        queue.add(imm);
                    }
                }
            }
        }
    }

    private int getMetalMaxHeat(BlockState state) {
        if (state.is(Blocks.GOLD_BLOCK)) {
            return MAX_GOLD_HEAT;
        }
        if (state.is(Blocks.COPPER_BLOCK)
                || state.is(Blocks.EXPOSED_COPPER)
                || state.is(Blocks.WEATHERED_COPPER)
                || state.is(Blocks.OXIDIZED_COPPER)
                || state.is(Blocks.WAXED_COPPER_BLOCK)) {
            return MAX_COPPER_HEAT;
        }
        return 0;
    }

    private void meltSnowAndIceAndFlood(ServerLevel level, RandomSource random, Map<BlockPos, Integer> heatMap) {
        Set<BlockPos> processed = new HashSet<>();

        for (Map.Entry<BlockPos, Integer> entry : heatMap.entrySet()) {
            if (entry.getValue() <= 0) {
                continue;
            }
            BlockPos origin = entry.getKey();

            for (BlockPos target : BlockPos.betweenClosed(
                    origin.offset(-MELT_RADIUS, -MELT_RADIUS, -MELT_RADIUS),
                    origin.offset(MELT_RADIUS, MELT_RADIUS, MELT_RADIUS)
            )) {
                BlockPos imm = target.immutable();
                if (!processed.add(imm)) {
                    continue;
                }

                BlockState targetState = level.getBlockState(imm);
                if (targetState.is(Blocks.SNOW) || targetState.is(Blocks.SNOW_BLOCK)) {
                    meltAndMaybeFlood(level, random, imm, false);
                } else if (targetState.is(Blocks.ICE) || targetState.is(Blocks.FROSTED_ICE)) {
                    level.setBlock(imm, Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
                }
            }
        }
    }

    private void meltAndMaybeFlood(ServerLevel level, RandomSource random, BlockPos snowPos, boolean heavyRunoff) {
        level.setBlock(snowPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);

        // If snow melts on a slope or low basin during heavy melt/rain, create a small water runoff puddle/flood
        int floodChance = heavyRunoff ? 12 : 28;
        if (random.nextInt(floodChance) == 0) {
            BlockPos below = snowPos.below();
            if (level.getBlockState(below).isSolidRender()) {
                for (Direction dir : Direction.Plane.HORIZONTAL) {
                    BlockPos side = snowPos.relative(dir);
                    BlockPos sideFloor = side.below();
                    if (level.getBlockState(side).isAir() && level.getBlockState(sideFloor).isSolidRender()) {
                        level.setBlock(side, Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
                        break;
                    }
                }
            }
        }
    }

    private void tryTriggerAvalanche(ServerLevel level, RandomSource random, BlockPos snowPos) {
        // Low chance per tick on steep snowy mountain slopes
        if (random.nextInt(90) != 0) {
            return;
        }

        // Check if there is a drop-off in front/below to simulate a steep slope
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos stepOut = snowPos.relative(dir);
            BlockPos stepDown = stepOut.below();
            if (level.getBlockState(stepOut).isAir() && level.getBlockState(stepDown).isAir()) {
                // Slide snow downward
                level.setBlock(snowPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);
                BlockPos fallTarget = stepDown;
                while (fallTarget.getY() > level.getMinY() + 1 && level.getBlockState(fallTarget.below()).isAir()) {
                    fallTarget = fallTarget.below();
                }
                level.setBlock(fallTarget, Blocks.SNOW_BLOCK.defaultBlockState(), Block.UPDATE_ALL);

                // Bury/damage any living entity caught in the slide
                AABB hitBox = new AABB(fallTarget).inflate(1.0);
                for (LivingEntity entity : level.getEntitiesOfClass(LivingEntity.class, hitBox, LivingEntity::isAlive)) {
                    entity.hurtServer(level, level.damageSources().freeze(), 3.0F);
                }
                break;
            }
        }
    }
}
