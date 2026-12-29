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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;

public class ThermalConductionMod implements ModInitializer {

    public static final String MOD_ID = "thermal_conduction";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    private static final int PLAYER_SCAN_RADIUS = 32;
    private static final int MELT_RADIUS = 3;

    private static final int MAX_COPPER_HEAT = 18;
    private static final int MAX_GOLD_HEAT = 24;

    private int tickCounter = 0;

    @Override
    public void onInitialize() {
        LOGGER.info("Thermal Conduction mod initialized!");
        ServerTickEvents.END_LEVEL_TICK.register(this::onLevelTick);
    }

    // Covers snow layers (Blocks.SNOW), full snow blocks (Blocks.SNOW_BLOCK), and powder snow
    private boolean isAnySnow(BlockState state) {
        return state.is(Blocks.SNOW) || state.is(Blocks.SNOW_BLOCK) || state.is(Blocks.POWDER_SNOW);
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

        if (tickCounter % 100 == 0) {
            LOGGER.info("Thermal Conduction ticking in {} with {} player(s)", level.dimension().identifier(), players.size());
        }

        RandomSource random = level.getRandom();
        Map<BlockPos, Integer> heatMap = new HashMap<>();
        Queue<BlockPos> conductionQueue = new ArrayDeque<>();
        Set<BlockPos> scannedCenters = new HashSet<>();

        for (ServerPlayer player : players) {
            BlockPos pPos = player.blockPosition();
            applyLavaProximityEffects(level, player, pPos);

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

        propagateHeatThroughMetals(level, heatMap, conductionQueue);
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
        BlockPos min = center.offset(-8, -32, -8);
        BlockPos max = center.offset(8, 24, 8);

        for (BlockPos pos : BlockPos.betweenClosed(min, max)) {
            BlockPos immPos = pos.immutable();
            BlockState state = level.getBlockState(immPos);

            if (state.is(Blocks.LAVA)) {
                seedHeatNeighbors(level, immPos, MAX_GOLD_HEAT, heatMap, conductionQueue);
                warmSurroundingBlocks(immPos, 3, heatMap);
            }

            int applianceHeat = getApplianceHeat(state);
            if (applianceHeat > 0) {
                warmSurroundingBlocks(immPos, applianceHeat + 1, heatMap);
                seedHeatNeighbors(level, immPos, applianceHeat * 4, heatMap, conductionQueue);

                if (isSmokeAppliance(state)) {
                    processChimneyDraft(level, immPos, heatMap);
                }
            }

            Holder<Biome> biome = level.getBiome(immPos);
            boolean warmBiome = biome.value().getBaseTemperature() >= 0.85F;
            if ((warmBiome || level.isRaining()) && isAnySnow(state)) {
                if (random.nextInt(18) == 0) {
                    meltAndMaybeFlood(level, random, immPos, true);
                }
            }

            if ((biome.is(BiomeTags.IS_MOUNTAIN) || biome.value().getBaseTemperature() <= 0.15F) && isAnySnow(state)) {
                tryTriggerAvalanche(level, random, immPos);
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
        BlockPos cursor = sourcePos.above();
        int steps = 0;

        while (steps < 20) {
            BlockState current = level.getBlockState(cursor);
            if (isChimneyMaterial(current)) {
                heatMap.merge(cursor.immutable(), 6, Math::max);
                cursor = cursor.above();
                steps++;
            } else {
                break;
            }
        }

        BlockPos ventCenter = steps >= 1 ? cursor : sourcePos.above(2);
        for (BlockPos roofPos : BlockPos.betweenClosed(ventCenter.offset(-5, -2, -5), ventCenter.offset(5, 3, 5))) {
            heatMap.merge(roofPos.immutable(), 5, Math::max);
        }
    }

    private boolean isChimneyMaterial(BlockState state) {
        return state.is(Blocks.BRICKS)
                || state.is(Blocks.STONE_BRICKS)
                || state.is(Blocks.COBBLESTONE)
                || state.is(Blocks.COBBLED_DEEPSLATE)
                || state.is(Blocks.DEEPSLATE_BRICKS)
                || state.is(Blocks.TUFF_BRICKS)
                || state.is(Blocks.MUD_BRICKS)
                || state.is(Blocks.OAK_PLANKS)
                || state.is(Blocks.SPRUCE_PLANKS)
                || state.is(Blocks.DARK_OAK_PLANKS);
    }

    private void warmSurroundingBlocks(BlockPos origin, int radius, Map<BlockPos, Integer> heatMap) {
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
        if (Blocks.COPPER_BLOCK.asList().contains(state.getBlock())) {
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
                if (isAnySnow(targetState)) {
                    meltAndMaybeFlood(level, random, imm, false);
                } else if (targetState.is(Blocks.ICE) || targetState.is(Blocks.FROSTED_ICE)) {
                    level.setBlock(imm, Blocks.WATER.defaultBlockState(), Block.UPDATE_ALL);
                }
            }
        }
    }

    private void meltAndMaybeFlood(ServerLevel level, RandomSource random, BlockPos snowPos, boolean heavyRunoff) {
        level.setBlock(snowPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);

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
        if (random.nextInt(10) != 0) {
            return;
        }

        if (!level.getBlockState(snowPos.above()).isAir()) {
            return;
        }

        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos lowerNeighbor = snowPos.relative(dir).below();
            BlockPos steeperNeighbor = lowerNeighbor.below();
            if (level.getBlockState(lowerNeighbor).isAir() || level.getBlockState(steeperNeighbor).isAir()) {
                level.setBlock(snowPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL);

                BlockPos fallTarget = snowPos.relative(dir).below();
                while (fallTarget.getY() > level.getMinY() + 1 && level.getBlockState(fallTarget.below()).isAir()) {
                    fallTarget = fallTarget.below();
                }
                if (level.getBlockState(fallTarget).isAir()) {
                    level.setBlock(fallTarget, Blocks.SNOW_BLOCK.defaultBlockState(), Block.UPDATE_ALL);
                }

                AABB hitBox = new AABB(fallTarget).inflate(1.2);
                for (LivingEntity entity : level.getEntitiesOfClass(LivingEntity.class, hitBox, LivingEntity::isAlive)) {
                    entity.hurtServer(level, level.damageSources().freeze(), 3.0F);
                }
                break;
            }
        }
    }
}
