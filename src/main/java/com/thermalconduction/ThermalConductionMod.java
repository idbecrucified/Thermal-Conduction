package com.thermalconduction;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.entity.LivingEntity;
import net.minecraft.registry.entry.RegistryEntry;
import net.minecraft.registry.tag.BiomeTags;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.state.property.Properties;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.biome.Biome;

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
        ServerTickEvents.END_WORLD_TICK.register(this::onWorldTick);
    }

    private void onWorldTick(ServerWorld world) {
        tickCounter++;
        if (tickCounter % 20 != 0) {
            return;
        }

        List<ServerPlayerEntity> players = world.getPlayers();
        if (players.isEmpty()) {
            return;
        }

        Random random = world.getRandom();
        Map<BlockPos, Integer> heatMap = new HashMap<>();
        Queue<BlockPos> conductionQueue = new ArrayDeque<>();
        Set<BlockPos> scannedCenters = new HashSet<>();

        for (ServerPlayerEntity player : players) {
            BlockPos pPos = player.getBlockPos();

            // 1. Lava proximity damage & radiant warmth
            applyLavaProximityEffects(world, player, pPos);

            // 2. Scan nearby blocks for heat sources, chimneys, avalanches, and melt/flood effects
            for (int dx = -PLAYER_SCAN_RADIUS; dx <= PLAYER_SCAN_RADIUS; dx += 16) {
                for (int dz = -PLAYER_SCAN_RADIUS; dz <= PLAYER_SCAN_RADIUS; dz += 16) {
                    BlockPos sectorCenter = new BlockPos(pPos.getX() + dx, pPos.getY(), pPos.getZ() + dz);
                    if (!scannedCenters.add(sectorCenter)) {
                        continue;
                    }
                    scanSector(world, random, sectorCenter, heatMap, conductionQueue);
                }
            }
        }

        // 3. Conduct heat through connected Copper and Gold blocks
        propagateHeatThroughMetals(world, heatMap, conductionQueue);

        // 4. Melt snow & ice around heated blocks and trigger runoff floods
        meltSnowAndIceAndFlood(world, random, heatMap);
    }

    private void applyLavaProximityEffects(ServerWorld world, ServerPlayerEntity player, BlockPos playerPos) {
        boolean nearLava = false;
        for (BlockPos pos : BlockPos.iterate(playerPos.add(-3, -2, -3), playerPos.add(3, 2, 3))) {
            if (world.getBlockState(pos).isOf(Blocks.LAVA)) {
                nearLava = true;
                break;
            }
        }

        if (nearLava && !player.isCreative() && !player.isSpectator()) {
            // Hurts players standing right next to or touching lava
            player.setOnFireFor(2);
            player.damage(world, world.getDamageSources().lava(), 2.0F);
        }
    }

    private void scanSector(
            ServerWorld world,
            Random random,
            BlockPos center,
            Map<BlockPos, Integer> heatMap,
            Queue<BlockPos> conductionQueue
    ) {
        BlockPos min = center.add(-8, -12, -8);
        BlockPos max = center.add(8, 16, 8);

        for (BlockPos pos : BlockPos.iterate(min, max)) {
            BlockState state = world.getBlockState(pos);

            // A. Lava sources conduct strong heat into adjacent copper/gold and warm nearby blocks
            if (state.isOf(Blocks.LAVA)) {
                seedHeatNeighbors(world, pos, MAX_GOLD_HEAT, heatMap, conductionQueue);
                warmSurroundingBlocks(world, pos, 2, heatMap);
            }

            // B. Furnaces (all types), campfires, and lanterns raise local temperature
            int applianceHeat = getApplianceHeat(state);
            if (applianceHeat > 0) {
                warmSurroundingBlocks(world, pos, applianceHeat, heatMap);
                seedHeatNeighbors(world, pos, applianceHeat * 3, heatMap, conductionQueue);

                // C. Chimneys: if a lit furnace or campfire has a vertical flue/chimney above it,
                // send heat up the chimney and melt snow on roofs above the chimney top
                if (isSmokeAppliance(state)) {
                    processChimneyDraft(world, pos, heatMap);
                }
            }

            // D. Realistic natural snowmelt & flood runoff in warm biomes or during rain
            RegistryEntry<Biome> biome = world.getBiome(pos);
            boolean warmBiome = biome.getKey().map(k -> false).orElse(false)
                    || biome.value().getTemperature() >= 0.85F;
            if ((warmBiome || world.isRaining()) && (state.isOf(Blocks.SNOW) || state.isOf(Blocks.SNOW_BLOCK))) {
                if (random.nextInt(18) == 0) {
                    meltAndMaybeFlood(world, random, pos, true);
                }
            }

            // E. Snowy mountain avalanches on steep slopes
            if (biome.isIn(BiomeTags.IS_MOUNTAIN) && (state.isOf(Blocks.SNOW_BLOCK) || state.isOf(Blocks.SNOW))) {
                tryTriggerAvalanche(world, random, pos);
            }
        }
    }

    private int getApplianceHeat(BlockState state) {
        boolean lit = state.contains(Properties.LIT) ? state.get(Properties.LIT) : true;

        if (!lit) {
            return 0;
        }

        if (state.isOf(Blocks.FURNACE) || state.isOf(Blocks.BLAST_FURNACE) || state.isOf(Blocks.SMOKER)) {
            return 4;
        }
        if (state.isOf(Blocks.CAMPFIRE) || state.isOf(Blocks.SOUL_CAMPFIRE)) {
            return 4;
        }
        if (state.isOf(Blocks.LANTERN) || state.isOf(Blocks.SOUL_LANTERN)) {
            return 2;
        }
        return 0;
    }

    private boolean isSmokeAppliance(BlockState state) {
        boolean lit = state.contains(Properties.LIT) ? state.get(Properties.LIT) : true;
        return lit && (
                state.isOf(Blocks.FURNACE)
                        || state.isOf(Blocks.BLAST_FURNACE)
                        || state.isOf(Blocks.SMOKER)
                        || state.isOf(Blocks.CAMPFIRE)
                        || state.isOf(Blocks.SOUL_CAMPFIRE)
        );
    }

    private void processChimneyDraft(ServerWorld world, BlockPos sourcePos, Map<BlockPos, Integer> heatMap) {
        // Trace upward through chimney/flue blocks (bricks, stone bricks, cobblestone, deepslate, campfire/open shaft)
        BlockPos cursor = sourcePos.up();
        int steps = 0;
        while (steps < 16) {
            BlockState current = world.getBlockState(cursor);
            if (isChimneyMaterial(current)) {
                heatMap.merge(cursor, 5, Math::max);
                cursor = cursor.up();
                steps++;
            } else {
                break;
            }
        }

        // If we climbed at least 2 blocks up a chimney, warm the roof area above the chimney top
        if (steps >= 2) {
            for (BlockPos roofPos : BlockPos.iterate(cursor.add(-3, -1, -3), cursor.add(3, 3, 3))) {
                heatMap.merge(roofPos, 4, Math::max);
            }
        }
    }

    private boolean isChimneyMaterial(BlockState state) {
        return state.isOf(Blocks.BRICKS)
                || state.isOf(Blocks.STONE_BRICKS)
                || state.isOf(Blocks.COBBLESTONE)
                || state.isOf(Blocks.COBBLED_DEEPSLATE)
                || state.isOf(Blocks.DEEPSLATE_BRICKS)
                || state.isOf(Blocks.TUFF_BRICKS)
                || state.isOf(Blocks.MUD_BRICKS);
    }

    private void warmSurroundingBlocks(ServerWorld world, BlockPos origin, int radius, Map<BlockPos, Integer> heatMap) {
        for (BlockPos pos : BlockPos.iterate(origin.add(-radius, -radius, -radius), origin.add(radius, radius, radius))) {
            double dist = Math.sqrt(origin.getSquaredDistance(pos));
            int heat = Math.max(0, radius + 1 - (int) Math.round(dist));
            if (heat > 0) {
                heatMap.merge(pos.toImmutable(), heat, Math::max);
            }
        }
    }

    private void seedHeatNeighbors(
            ServerWorld world,
            BlockPos sourcePos,
            int initialHeat,
            Map<BlockPos, Integer> heatMap,
            Queue<BlockPos> conductionQueue
    ) {
        for (Direction dir : Direction.values()) {
            BlockPos neighbor = sourcePos.offset(dir);
            int maxMetalHeat = getMetalMaxHeat(world.getBlockState(neighbor));
            if (maxMetalHeat > 0) {
                int heat = Math.min(maxMetalHeat, initialHeat);
                if (heat > heatMap.getOrDefault(neighbor, 0)) {
                    heatMap.put(neighbor.toImmutable(), heat);
                    conductionQueue.add(neighbor.toImmutable());
                }
            }
        }
    }

    private void propagateHeatThroughMetals(ServerWorld world, Map<BlockPos, Integer> heatMap, Queue<BlockPos> queue) {
        while (!queue.isEmpty()) {
            BlockPos current = queue.poll();
            int currentHeat = heatMap.getOrDefault(current, 0);
            if (currentHeat <= 1) {
                continue;
            }

            for (Direction dir : Direction.values()) {
                BlockPos next = current.offset(dir);
                int maxMetalHeat = getMetalMaxHeat(world.getBlockState(next));
                if (maxMetalHeat > 0) {
                    int nextHeat = Math.min(maxMetalHeat, currentHeat - 1);
                    if (nextHeat > heatMap.getOrDefault(next, 0)) {
                        heatMap.put(next.toImmutable(), nextHeat);
                        queue.add(next.toImmutable());
                    }
                }
            }
        }
    }

    private int getMetalMaxHeat(BlockState state) {
        if (state.isOf(Blocks.GOLD_BLOCK)) {
            return MAX_GOLD_HEAT;
        }
        if (state.isOf(Blocks.COPPER_BLOCK)
                || state.isOf(Blocks.EXPOSED_COPPER)
                || state.isOf(Blocks.WEATHERED_COPPER)
                || state.isOf(Blocks.OXIDIZED_COPPER)
                || state.isOf(Blocks.WAXED_COPPER_BLOCK)) {
            return MAX_COPPER_HEAT;
        }
        return 0;
    }

    private void meltSnowAndIceAndFlood(ServerWorld world, Random random, Map<BlockPos, Integer> heatMap) {
        Set<BlockPos> processed = new HashSet<>();

        for (Map.Entry<BlockPos, Integer> entry : heatMap.entrySet()) {
            if (entry.getValue() <= 0) {
                continue;
            }
            BlockPos origin = entry.getKey();

            for (BlockPos target : BlockPos.iterate(
                    origin.add(-MELT_RADIUS, -MELT_RADIUS, -MELT_RADIUS),
                    origin.add(MELT_RADIUS, MELT_RADIUS, MELT_RADIUS)
            )) {
                if (!processed.add(target.toImmutable())) {
                    continue;
                }

                BlockState targetState = world.getBlockState(target);
                if (targetState.isOf(Blocks.SNOW) || targetState.isOf(Blocks.SNOW_BLOCK)) {
                    meltAndMaybeFlood(world, random, target, false);
                } else if (targetState.isOf(Blocks.ICE) || targetState.isOf(Blocks.FROSTED_ICE)) {
                    world.setBlockState(target, Blocks.WATER.getDefaultState(), Block.NOTIFY_ALL);
                }
            }
        }
    }

    private void meltAndMaybeFlood(ServerWorld world, Random random, BlockPos snowPos, boolean heavyRunoff) {
        world.setBlockState(snowPos, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);

        // If snow melts on a slope or low basin during heavy melt/rain, create a small water runoff puddle/flood
        int floodChance = heavyRunoff ? 12 : 28;
        if (random.nextInt(floodChance) == 0) {
            BlockPos below = snowPos.down();
            if (world.getBlockState(below).isSolidBlock(world, below)) {
                for (Direction dir : Direction.Type.HORIZONTAL) {
                    BlockPos side = snowPos.offset(dir);
                    BlockPos sideFloor = side.down();
                    if (world.getBlockState(side).isAir() && world.getBlockState(sideFloor).isSolidBlock(world, sideFloor)) {
                        world.setBlockState(side, Blocks.WATER.getDefaultState(), Block.NOTIFY_ALL);
                        break;
                    }
                }
            }
        }
    }

    private void tryTriggerAvalanche(ServerWorld world, Random random, BlockPos snowPos) {
        // Low chance per tick on steep snowy mountain slopes
        if (random.nextInt(90) != 0) {
            return;
        }

        // Check if there is a drop-off in front/below to simulate a steep slope
        for (Direction dir : Direction.Type.HORIZONTAL) {
            BlockPos stepOut = snowPos.offset(dir);
            BlockPos stepDown = stepOut.down();
            if (world.getBlockState(stepOut).isAir() && world.getBlockState(stepDown).isAir()) {
                // Slide snow downward
                world.setBlockState(snowPos, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
                BlockPos fallTarget = stepDown;
                while (fallTarget.getY() > world.getBottomY() + 1 && world.getBlockState(fallTarget.down()).isAir()) {
                    fallTarget = fallTarget.down();
                }
                world.setBlockState(fallTarget, Blocks.SNOW_BLOCK.getDefaultState(), Block.NOTIFY_ALL);

                // Bury/damage any living entity caught in the slide
                Box hitBox = new Box(fallTarget).expand(1.0);
                for (LivingEntity entity : world.getEntitiesByClass(LivingEntity.class, hitBox, e -> e.isAlive())) {
                    entity.damage(world, world.getDamageSources().freeze(), 3.0F);
                }
                break;
            }
        }
    }
}
