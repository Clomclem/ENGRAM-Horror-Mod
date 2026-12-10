package horror.blueice129.feature;

import horror.blueice129.HorrorMod129;
import horror.blueice129.data.HorrorModPersistentState;
import horror.blueice129.utils.BlockTypes;
import horror.blueice129.utils.LineOfSightUtils;
import horror.blueice129.utils.StructurePlacer;
import horror.blueice129.utils.SurfaceFinder;
import horror.blueice129.utils.TorchPlacer;
import net.minecraft.block.Block;
import net.minecraft.block.BlockState;
import net.minecraft.block.Blocks;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.FurnaceBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.ChunkPos;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One cave pre-mining run, executed in small slices on the server thread.
 * <p>
 * Everything touches the world, so nothing here may run on another thread. Instead the work is
 * split into phases and {@link #step()} is called once per server tick; it works for a few
 * milliseconds, then returns and resumes next tick. Each phase keeps its progress in fields.
 * <p>
 * Phases: find starter block → explore cave (and mine exposed ores) → scan light → torches →
 * extra blocks → plan stairs → build stairs → entrance torches → pillar → finish.
 */
public class CavePreMineJob {

    private enum Phase {
        FIND_STARTER, EXPLORE, LIGHT_SCAN, TORCHES, EXTRAS, STAIR_PLAN, STAIR_APPLY, ENTRANCE_TORCHES, PILLAR, FINISH, DONE
    }

    /** Time spent per server tick. */
    private static final long BUDGET_NANOS = 3_000_000L;
    private static final int MAX_ATTEMPTS = 10;
    private static final int MAX_Y = 55; // no cave work at or above the surface
    private static final int VIEW_DISTANCE = 16 * 10;
    private static final int MIN_CAVE_DISTANCE_SQUARED = 100 * 100;
    /** The job pauses while the player is closer than this to the spot it is building... */
    private static final double PAUSE_DISTANCE = 64.0;
    /** ...and resumes once they are farther than this (gap avoids flicker at the edge). */
    private static final double RESUME_DISTANCE = 80.0;
    /** Give up if the player has stayed near for this many ticks in total (10 minutes). */
    private static final int MAX_PAUSED_TICKS = 20 * 60 * 10;
    private static final int MAX_CAVE_BLOCKS = 30_000; // safety cap on BFS size
    private static final int MIN_CAVE_BLOCKS = 50;
    /** Cheap placement: tell clients, skip neighbour updates. */
    private static final int QUIET = Block.NOTIFY_LISTENERS;
    private static final Direction[] CARDINALS = { Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST };
    private static final Direction[] ALL_DIRECTIONS = Direction.values();

    private final ServerWorld world;
    private final BlockPos playerPos;
    private final ServerPlayerEntity player;
    private final Random random = Random.create();

    /** Chunk-loaded results, cleared every tick because chunks can unload between ticks. */
    private final Map<Long, Boolean> chunkLoadedMemo = new HashMap<>();

    private Phase phase = Phase.FIND_STARTER;
    private long deadline;
    private int attempts = 0;
    private int ticksUsed = 0;
    private boolean paused = false;
    private int pausedTicks = 0;
    private boolean succeeded = false;

    // --- FIND_STARTER ---
    private List<BlockPos> candidates;
    private int candidateIndex;
    private int searchMinY;
    private int searchMaxY;
    private BlockPos starterPos;

    // --- EXPLORE ---
    private ArrayDeque<BlockPos> queue;
    private Set<BlockPos> visited;
    private List<BlockPos> caveAir;
    private Set<BlockPos> processedOres;
    private Map<BlockPos, Integer> groundCache;
    private Set<BlockPos> solidKnown;
    private int oresMined;

    // --- LIGHT_SCAN / TORCHES ---
    private static final class LightEntry {
        final BlockPos pos;
        int light;

        LightEntry(BlockPos pos, int light) {
            this.pos = pos;
            this.light = light;
        }
    }

    private Set<BlockPos> caveAirSet;
    private List<LightEntry> lightEntries;
    private int lightIndex;
    private int torchIndex;
    private Map<Long, BlockPos> torchGrid;
    private int torchesPlaced;

    // --- EXTRAS ---
    private List<BlockPos> extraCandidates;
    private int extraIndex;
    private int extraHandled;
    private int extraMax;
    private int extraBlocksPlaced;

    // --- STAIRS ---
    private final Map<Long, Integer> surfaceYCache = new HashMap<>();
    private List<BlockPos> stairBlocks;
    private BlockPos planPos;
    private Direction planDirection;
    private int turnsMade;
    private int blocksSinceLastTurn;
    private int stairLength;
    private BlockPos entrancePos;
    private int applyIndex;
    private int torchDistance;
    private Direction stairDirection;

    // --- ENTRANCE ---
    private int entranceTorchTarget;
    private int entranceAttempts;
    private int entranceTorchesPlaced;
    private Set<BlockPos> entranceTorchPositions;
    private BlockPos pillarBase;
    private int pillarHeight;
    private int pillarIndex;
    private boolean pillarStarted;

    public CavePreMineJob(ServerWorld world, BlockPos playerPos, ServerPlayerEntity player) {
        this.world = world;
        this.playerPos = playerPos;
        this.player = player;
    }

    // =====================================================================================
    // Driver
    // =====================================================================================

    /**
     * Runs one slice of work. Call once per server tick, on the server thread.
     *
     * @return true when the job is finished (successfully or not) and can be dropped
     */
    public boolean step() {
        deadline = System.nanoTime() + BUDGET_NANOS;
        chunkLoadedMemo.clear();

        if (player.isRemoved() || !player.isPartOfGame()) {
            HorrorMod129.LOGGER.info("Cave Pre-Miner: player left the game or died, stopping");
            return true;
        }

        // Don't build in front of the player: wait until they have moved away
        if (playerNearWork()) {
            if (!paused) {
                paused = true;
                HorrorMod129.LOGGER.info("Cave Pre-Miner: player is near the work site, pausing");
            }
            if (++pausedTicks > MAX_PAUSED_TICKS) {
                HorrorMod129.LOGGER.info("Cave Pre-Miner: player stayed near for too long, giving up");
                return true;
            }
            return false;
        }
        if (paused) {
            paused = false;
            HorrorMod129.LOGGER.info("Cave Pre-Miner: player moved away, resuming");
        }
        ticksUsed++;

        try {
            while (phase != Phase.DONE && !overBudget()) {
                switch (phase) {
                    case FIND_STARTER -> findStarterStep();
                    case EXPLORE -> exploreStep();
                    case LIGHT_SCAN -> lightScanStep();
                    case TORCHES -> torchesStep();
                    case EXTRAS -> extrasStep();
                    case STAIR_PLAN -> stairPlanStep();
                    case STAIR_APPLY -> stairApplyStep();
                    case ENTRANCE_TORCHES -> entranceTorchesStep();
                    case PILLAR -> pillarStep();
                    case FINISH -> finish();
                    default -> phase = Phase.DONE;
                }
            }
        } catch (Exception e) {
            HorrorMod129.LOGGER.error("Cave Pre-Miner: failed, abandoning job", e);
            return true;
        }
        return phase == Phase.DONE;
    }

    /** Where the job is currently changing blocks, or null in phases that only read the world. */
    private BlockPos currentWorkPos() {
        return switch (phase) {
            case EXPLORE, LIGHT_SCAN, TORCHES, EXTRAS -> starterPos;
            case STAIR_APPLY -> (stairBlocks == null || stairBlocks.isEmpty()) ? null
                    : stairBlocks.get(Math.min(applyIndex, stairBlocks.size() - 1));
            case ENTRANCE_TORCHES, PILLAR -> entrancePos;
            default -> null;
        };
    }

    private boolean playerNearWork() {
        BlockPos work = currentWorkPos();
        if (work == null || player.getWorld() != world) {
            return false;
        }
        double limit = paused ? RESUME_DISTANCE : PAUSE_DISTANCE;
        return player.squaredDistanceTo(Vec3d.ofCenter(work)) < limit * limit;
    }

    private boolean overBudget() {
        return System.nanoTime() >= deadline;
    }

    // =====================================================================================
    // Chunk guards (never let a read/write force a synchronous chunk load on the server thread)
    // =====================================================================================

    private boolean chunkLoaded(int chunkX, int chunkZ) {
        return chunkLoadedMemo.computeIfAbsent(ChunkPos.toLong(chunkX, chunkZ),
                key -> world.getChunkManager().getWorldChunk(chunkX, chunkZ) != null);
    }

    /** True if the chunk holding this position is loaded (enough for reads). */
    private boolean readable(BlockPos pos) {
        return chunkLoaded(pos.getX() >> 4, pos.getZ() >> 4);
    }

    /** True if the chunk and all 8 neighbours are loaded (needed for writes, which notify neighbours). */
    private boolean areaLoaded(BlockPos pos) {
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (!chunkLoaded(chunkX + dx, chunkZ + dz)) {
                    return false;
                }
            }
        }
        return true;
    }

    // =====================================================================================
    // FIND_STARTER
    // =====================================================================================

    private void findStarterStep() {
        if (candidates == null) {
            buildCandidates();
        }
        while (candidateIndex < candidates.size()) {
            if (overBudget()) {
                return;
            }
            BlockPos found = evaluateCandidate(candidates.get(candidateIndex++));
            if (found != null) {
                onStarterFound(found);
                return;
            }
        }
        failAttempt("no cave floor found");
    }

    /** Candidate positions, far to near, in rings around the player (same pattern as before). */
    private void buildCandidates() {
        int chunkRadius = 13;
        int maxDistance = chunkRadius * 16;
        searchMinY = world.getBottomY();
        searchMaxY = Math.min(48, world.getTopY() - 1);
        int idealY = searchMinY + random.nextInt(searchMaxY - searchMinY + 1);

        int stepSize = 16;
        int angularSteps = 8;
        int ySearchRange = 30;
        int yStepSize = 5;

        int[] yOffsets = new int[ySearchRange / yStepSize * 2 + 1];
        for (int i = 0; i < yOffsets.length; i++) {
            yOffsets[i] = (i - yOffsets.length / 2) * yStepSize;
        }

        candidates = new ArrayList<>();
        Set<BlockPos> seen = new HashSet<>();
        for (int distance = maxDistance; distance >= stepSize; distance -= stepSize) {
            for (int i = 0; i < angularSteps; i++) {
                double angle = (2 * Math.PI * i) / angularSteps;
                int x = playerPos.getX() + (int) (distance * Math.cos(angle));
                int z = playerPos.getZ() + (int) (distance * Math.sin(angle));
                for (int yOffset : yOffsets) {
                    int y = idealY + yOffset;
                    if (y < searchMinY || y > searchMaxY) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(x, y, z);
                    if (seen.add(pos)) {
                        candidates.add(pos);
                    }
                }
            }
        }
        candidateIndex = 0;
    }

    private BlockPos evaluateCandidate(BlockPos checkPos) {
        if (!areaLoaded(checkPos)) {
            return null;
        }
        BlockState state = world.getBlockState(checkPos);
        BlockPos solidPos;
        if (state.isOf(Blocks.CAVE_AIR) || state.isOf(Blocks.AIR)) {
            solidPos = findSolidBlockBelow(checkPos);
        } else {
            BlockPos airPos = findAirBlockBelow(checkPos);
            solidPos = airPos == null ? null : findSolidBlockBelow(airPos);
        }
        return solidPos == null ? null : solidPos.up();
    }

    private BlockPos findSolidBlockBelow(BlockPos start) {
        BlockPos pos = start;
        while (pos.getY() >= searchMinY) {
            if (world.getBlockState(pos).isSolidBlock(world, pos)) {
                return pos;
            }
            pos = pos.down();
        }
        return null;
    }

    private BlockPos findAirBlockBelow(BlockPos start) {
        for (int i = 0; i <= 5; i++) {
            BlockPos check = start.down(i);
            if (check.getY() < searchMinY || check.getY() > searchMaxY) {
                continue;
            }
            BlockState state = world.getBlockState(check);
            if (state.isOf(Blocks.CAVE_AIR) || state.isOf(Blocks.AIR)) {
                return check;
            }
        }
        return null;
    }

    private void onStarterFound(BlockPos found) {
        HorrorModPersistentState state = HorrorModPersistentState.getServerState(world.getServer());
        for (BlockPos existing : state.getPositionList("preminedCaveLocations")) {
            if (found.getSquaredDistance(existing) < MIN_CAVE_DISTANCE_SQUARED) {
                failAttempt("too close to an existing pre-mined cave");
                return;
            }
        }

        starterPos = found;
        HorrorMod129.LOGGER.info("Cave Pre-Miner: Found starter block at " + starterPos);

        queue = new ArrayDeque<>();
        visited = new HashSet<>();
        caveAir = new ArrayList<>();
        processedOres = new HashSet<>();
        groundCache = new HashMap<>();
        solidKnown = new HashSet<>();
        oresMined = 0;
        queue.add(starterPos);
        visited.add(starterPos);
        phase = Phase.EXPLORE;
    }

    private void failAttempt(String reason) {
        attempts++;
        HorrorMod129.LOGGER.info("Cave Pre-Miner: attempt " + attempts + "/" + MAX_ATTEMPTS + " failed (" + reason + ")");
        candidates = null;
        candidateIndex = 0;
        phase = Phase.FIND_STARTER;
        if (attempts >= MAX_ATTEMPTS) {
            HorrorMod129.LOGGER.warn("Cave Pre-Miner: giving up, no suitable cave found");
            succeeded = false;
            phase = Phase.DONE;
        }
    }

    // =====================================================================================
    // EXPLORE: BFS through cave air, mining exposed ore veins on the way
    // =====================================================================================

    private void exploreStep() {
        while (!queue.isEmpty()) {
            if (overBudget()) {
                return;
            }
            BlockPos current = queue.poll();
            caveAir.add(current);
            if (caveAir.size() >= MAX_CAVE_BLOCKS) {
                queue.clear();
                break;
            }

            Integer groundLevel = findGroundLevel(current);
            if (groundLevel == null) {
                continue;
            }

            for (Direction direction : ALL_DIRECTIONS) {
                BlockPos neighbor = current.offset(direction);
                if (neighbor.getY() > MAX_Y) {
                    continue;
                }
                if (neighbor.getSquaredDistance(starterPos) > 50 * 50) {
                    continue;
                }
                if (visited.contains(neighbor) || processedOres.contains(neighbor)) {
                    continue;
                }
                if (!readable(neighbor)) {
                    continue;
                }

                BlockState neighborState = world.getBlockState(neighbor);
                if (neighborState.isOf(Blocks.CAVE_AIR) || neighborState.isOf(Blocks.AIR)) {
                    if (direction == Direction.UP && neighbor.getY() - groundLevel > 4) {
                        continue; // at most 4 blocks above the ground
                    }
                    queue.add(neighbor);
                    visited.add(neighbor);
                } else if (BlockTypes.isOreBlock(neighborState)) {
                    oresMined += mineOreVein(neighbor);
                }
            }
        }

        if (caveAir.size() < MIN_CAVE_BLOCKS) {
            failAttempt("cave too small (" + caveAir.size() + " blocks)");
            return;
        }
        startLightScan();
    }

    /** Y of the solid block below (searching 8 down), or null if there is none. */
    private Integer findGroundLevel(BlockPos pos) {
        Integer cached = groundCache.get(pos);
        if (cached != null) {
            return cached;
        }
        for (int i = 1; i <= 8; i++) {
            BlockPos below = pos.down(i);
            if (below.getY() > MAX_Y) {
                continue;
            }
            boolean solid = solidKnown.contains(below);
            if (!solid && world.getBlockState(below).isSolidBlock(world, below)) {
                solidKnown.add(below);
                solid = true;
            }
            if (solid) {
                groundCache.put(pos, below.getY());
                return below.getY();
            }
        }
        return null;
    }

    private int mineOreVein(BlockPos startOre) {
        int mined = 0;
        ArrayDeque<BlockPos> oreQueue = new ArrayDeque<>();
        oreQueue.add(startOre);
        processedOres.add(startOre);

        while (!oreQueue.isEmpty()) {
            BlockPos currentOre = oreQueue.poll();
            BlockState state = world.getBlockState(currentOre);
            if (!BlockTypes.isOreBlock(state)) {
                continue;
            }

            if (!LineOfSightUtils.isBlockRenderedOnScreen(player, currentOre, VIEW_DISTANCE)) {
                world.breakBlock(currentOre, false);
                mined++;
                // 25% chance to also break one adjacent non-ore block
                if (random.nextInt(100) < 25) {
                    List<Direction> shuffled = new ArrayList<>(Arrays.asList(ALL_DIRECTIONS));
                    Collections.shuffle(shuffled);
                    for (Direction dir : shuffled) {
                        BlockPos adjacent = currentOre.offset(dir);
                        if (!readable(adjacent)) {
                            continue;
                        }
                        BlockState adjacentState = world.getBlockState(adjacent);
                        if (!BlockTypes.isOreBlock(adjacentState) && !adjacentState.isAir()
                                && !LineOfSightUtils.isBlockRenderedOnScreen(player, adjacent, VIEW_DISTANCE)) {
                            world.breakBlock(adjacent, false);
                            break;
                        }
                    }
                }
            }

            for (Direction direction : ALL_DIRECTIONS) {
                BlockPos neighbor = currentOre.offset(direction);
                if (processedOres.contains(neighbor) || !readable(neighbor)) {
                    continue;
                }
                if (BlockTypes.isOreBlock(world.getBlockState(neighbor))) {
                    oreQueue.add(neighbor);
                    processedOres.add(neighbor);
                }
            }
        }
        return mined;
    }

    // =====================================================================================
    // LIGHT_SCAN + TORCHES
    // =====================================================================================

    private void startLightScan() {
        caveAirSet = new HashSet<>(caveAir);
        lightEntries = new ArrayList<>(caveAir.size());
        lightIndex = 0;
        phase = Phase.LIGHT_SCAN;
    }

    private void lightScanStep() {
        while (lightIndex < caveAir.size()) {
            if (overBudget()) {
                return;
            }
            BlockPos pos = caveAir.get(lightIndex++);
            lightEntries.add(new LightEntry(pos, world.getLightLevel(pos)));
        }
        // Darkest first
        lightEntries.sort(Comparator.comparingInt(entry -> entry.light));
        torchIndex = 0;
        torchGrid = new HashMap<>();
        torchesPlaced = 0;
        phase = Phase.TORCHES;
    }

    private void torchesStep() {
        while (torchIndex < lightEntries.size()) {
            if (overBudget()) {
                return;
            }
            LightEntry entry = lightEntries.get(torchIndex);
            // The very first position is skipped (kept from the original behaviour)
            if (torchIndex++ == 0) {
                continue;
            }
            considerTorchAt(entry);
        }
        startExtras();
    }

    private void considerTorchAt(LightEntry entry) {
        BlockPos pos = entry.pos;
        if (pos.getY() > MAX_Y) {
            return;
        }
        if (entry.light > 2) {
            return; // already lit by an earlier torch
        }

        final int minTorchDistance = 10;
        int gridX = Math.floorDiv(pos.getX(), minTorchDistance);
        int gridY = Math.floorDiv(pos.getY(), minTorchDistance);
        int gridZ = Math.floorDiv(pos.getZ(), minTorchDistance);

        for (int dx = -1; dx <= 1; dx++) {
            for (int dy = -1; dy <= 1; dy++) {
                for (int dz = -1; dz <= 1; dz++) {
                    BlockPos existing = torchGrid.get(gridKey(gridX + dx, gridY + dy, gridZ + dz));
                    if (existing != null && pos.getSquaredDistance(existing) < minTorchDistance * minTorchDistance) {
                        return;
                    }
                }
            }
        }

        if (!isSuitableForTorch(pos)) {
            return;
        }
        if (random.nextInt(100) < 20) {
            return; // 20% chance to skip this torch
        }

        // Jitter the torch within 3 blocks to break up grid patterns
        BlockPos torchPos = pos;
        boolean placed = false;
        for (int tries = 0; tries < 10 && !placed; tries++) {
            BlockPos horizontal = new BlockPos(pos.getX() + random.nextInt(7) - 3, pos.getY(),
                    pos.getZ() + random.nextInt(7) - 3);
            BlockPos groundPos = findTorchGround(horizontal);
            if (groundPos != null && groundPos.getY() <= MAX_Y && isSuitableForTorch(groundPos)) {
                torchPos = groundPos;
                placed = TorchPlacer.placeTorch(world, torchPos, random, player, QUIET);
                break;
            }
        }
        if (!placed) {
            torchPos = pos;
            placed = TorchPlacer.placeTorch(world, torchPos, random, player, QUIET);
        }

        if (placed) {
            torchesPlaced++;
            torchGrid.put(gridKey(gridX, gridY, gridZ), torchPos);
            world.updateNeighbors(torchPos, Blocks.TORCH);
            refreshLightNear(pos);
        }
    }

    private BlockPos findTorchGround(BlockPos horizontal) {
        for (int dy = 0; dy <= 8; dy++) {
            BlockPos below = horizontal.down(dy);
            if (below.getY() < world.getBottomY() || below.getY() > MAX_Y) {
                continue;
            }
            if (world.getBlockState(below).isSideSolidFullSquare(world, below, Direction.UP)) {
                return below.up();
            }
        }
        for (int dy = 1; dy <= 4; dy++) {
            BlockPos above = horizontal.up(dy);
            if (above.getY() > MAX_Y) {
                break;
            }
            BlockPos belowAbove = above.down();
            if (world.getBlockState(belowAbove).isSideSolidFullSquare(world, belowAbove, Direction.UP)) {
                return above;
            }
        }
        return null;
    }

    /** Re-read light only for cave blocks a new torch can reach (instead of scanning a 31³ box). */
    private void refreshLightNear(BlockPos center) {
        for (LightEntry entry : lightEntries) {
            if (Math.abs(entry.pos.getX() - center.getX()) <= 15
                    && Math.abs(entry.pos.getY() - center.getY()) <= 15
                    && Math.abs(entry.pos.getZ() - center.getZ()) <= 15) {
                entry.light = world.getLightLevel(entry.pos);
            }
        }
    }

    private static long gridKey(int x, int y, int z) {
        return (((long) x) << 40) | (((long) y & 0xFFFFL) << 20) | (z & 0xFFFFL);
    }

    /** Cheap checks first, the expensive line-of-sight check last. */
    private boolean isSuitableForTorch(BlockPos pos) {
        if (pos.getY() > MAX_Y || !areaLoaded(pos)) {
            return false;
        }
        BlockPos below = pos.down();
        if (!world.getBlockState(below).isSideSolidFullSquare(world, below, Direction.UP)) {
            return false;
        }
        if (!(caveAirSet.contains(pos) || world.getBlockState(pos).isOf(Blocks.AIR))) {
            return false;
        }
        if (world.getLightLevel(pos) > 4) {
            return false;
        }
        return !isVisibleToPlayer(pos);
    }

    private boolean isVisibleToPlayer(BlockPos pos) {
        if (isInWideFovCone(pos)) {
            return isEnhancedVisible(pos);
        }
        return LineOfSightUtils.isBlockRenderedOnScreen(player, pos, VIEW_DISTANCE);
    }

    /** Roughly inside the player's view (a wider cone than the real FOV, to catch edge cases). */
    private boolean isInWideFovCone(BlockPos pos) {
        Vec3d look = player.getRotationVector();
        Vec3d toPos = new Vec3d(pos.getX() - player.getX(), pos.getY() - player.getEyeY(),
                pos.getZ() - player.getZ()).normalize();
        return look.dotProduct(toPos) > -0.2;
    }

    /** Also checks the blocks around a torch position, since the torch can be seen via its glow. */
    private boolean isEnhancedVisible(BlockPos pos) {
        if (LineOfSightUtils.isBlockRenderedOnScreen(player, pos, VIEW_DISTANCE)) {
            return true;
        }
        for (int dy = 1; dy <= 2; dy++) {
            if (LineOfSightUtils.isBlockRenderedOnScreen(player, pos.up(dy), VIEW_DISTANCE)) {
                return true;
            }
        }
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = -4; dx <= 4; dx++) {
                for (int dz = -4; dz <= 4; dz++) {
                    if ((dx == 0 && dz == 0 && dy == 0) || dx * dx + dz * dz > 16) {
                        continue;
                    }
                    if (LineOfSightUtils.isBlockRenderedOnScreen(player, pos.add(dx, dy, dz), VIEW_DISTANCE)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    // =====================================================================================
    // EXTRAS: up to 2 of furnace / crafting table / cobblestone pillar
    // =====================================================================================

    private void startExtras() {
        extraMax = random.nextInt(3); // 0, 1 or 2
        extraCandidates = new ArrayList<>();
        if (extraMax > 0) {
            // Shuffled scan that stops after extraMax targets = the same as picking randomly
            // among suitable positions, without checking every cave block.
            extraCandidates.addAll(caveAir);
            Collections.shuffle(extraCandidates);
        }
        extraIndex = 0;
        extraHandled = 0;
        extraBlocksPlaced = 0;
        phase = Phase.EXTRAS;
    }

    private void extrasStep() {
        while (extraIndex < extraCandidates.size() && extraHandled < extraMax) {
            if (overBudget()) {
                return;
            }
            BlockPos target = extraCandidates.get(extraIndex++);
            if (!isSuitableForExtra(target)) {
                continue;
            }
            extraHandled++;

            int roll = random.nextInt(100);
            boolean placed = false;
            if (roll < 20) {
                placed = placeFurnaceAt(target);
            } else if (roll < 60) {
                placed = placeCraftingTableAt(target);
            } else if (roll < 90) {
                placed = placeCobblestonePillarAt(target);
            }
            if (placed) {
                extraBlocksPlaced++;
            }
        }
        startStairPlan();
    }

    private boolean isSuitableForExtra(BlockPos pos) {
        if (pos.getY() > MAX_Y || !areaLoaded(pos)) {
            return false;
        }
        BlockPos below = pos.down();
        if (!world.getBlockState(below).isSolidBlock(world, below)) {
            return false;
        }
        BlockState state = world.getBlockState(pos);
        if (!(state.isOf(Blocks.AIR) || state.isOf(Blocks.CAVE_AIR))) {
            return false;
        }
        return !LineOfSightUtils.isBlockRenderedOnScreen(player, pos, VIEW_DISTANCE);
    }

    private boolean placeFurnaceAt(BlockPos pos) {
        if (!areaLoaded(pos) || !world.getBlockState(pos).isAir()) {
            return false;
        }
        world.setBlockState(pos, Blocks.FURNACE.getDefaultState(), Block.NOTIFY_ALL);
        BlockEntity blockEntity = world.getBlockEntity(pos);
        if (blockEntity instanceof FurnaceBlockEntity furnace) {
            furnace.setStack(1, new ItemStack(Items.COAL, random.nextInt(64) + 1));
            ItemStack input = new ItemStack(random.nextBoolean() ? Items.RAW_IRON
                    : (random.nextBoolean() ? Items.RAW_GOLD : Items.BEEF), random.nextInt(64) + 1);
            furnace.setStack(0, input);
        }
        return true;
    }

    private boolean placeCraftingTableAt(BlockPos pos) {
        if (pos.getY() > MAX_Y || !areaLoaded(pos) || !world.getBlockState(pos).isAir()) {
            return false;
        }
        world.setBlockState(pos, Blocks.CRAFTING_TABLE.getDefaultState(), Block.NOTIFY_ALL);
        return true;
    }

    private boolean placeCobblestonePillarAt(BlockPos base) {
        if (base.getY() > MAX_Y || !areaLoaded(base)) {
            return false;
        }
        boolean placedAny = false;
        for (int i = 0; i < 4; i++) {
            BlockPos p = base.up(i);
            if (p.getY() <= MAX_Y && world.getBlockState(p).isAir()) {
                world.setBlockState(p, Blocks.COBBLESTONE.getDefaultState(), QUIET);
                placedAny = true;
            }
        }
        return placedAny;
    }

    // =====================================================================================
    // STAIRS: plan a path up to the surface, then build it
    // =====================================================================================

    private int surfaceY(int x, int z) {
        long key = ((long) x << 32) | (z & 0xFFFFFFFFL);
        Integer cached = surfaceYCache.get(key);
        if (cached == null) {
            cached = SurfaceFinder.findPointSurfaceY(world, x, z, true, false, true);
            surfaceYCache.put(key, cached);
        }
        return cached;
    }

    private void startStairPlan() {
        stairBlocks = new ArrayList<>();
        planPos = starterPos;
        planDirection = CARDINALS[random.nextInt(4)];
        turnsMade = 0;
        blocksSinceLastTurn = 0;
        stairLength = 0;
        phase = Phase.STAIR_PLAN;
    }

    private void stairPlanStep() {
        final int maxTurns = 5;
        final int minBlocksBetweenTurns = 6;

        while (true) {
            if (overBudget()) {
                return;
            }
            if (planPos.getY() >= 130) {
                break;
            }
            if (!areaLoaded(planPos)) {
                abandonStairs("path leaves loaded chunks");
                return;
            }

            int surface = surfaceY(planPos.getX(), planPos.getZ());
            if (surface != -1 && planPos.getY() >= surface) {
                stairBlocks.add(planPos);
                stairLength++;
                break;
            }
            if (surface == -1 && planPos.getY() >= 60) {
                abandonStairs("no surface found");
                return;
            }

            stairBlocks.add(planPos);

            if (blocksSinceLastTurn >= minBlocksBetweenTurns && turnsMade < maxTurns && random.nextInt(100) < 10) {
                planDirection = random.nextBoolean() ? planDirection.rotateYCounterclockwise()
                        : planDirection.rotateYClockwise();
                turnsMade++;
                blocksSinceLastTurn = 0;
            }

            planPos = planPos.up().offset(planDirection);
            stairLength++;
            blocksSinceLastTurn++;
        }

        // First stair at or above the surface is the entrance
        entrancePos = null;
        for (BlockPos pos : stairBlocks) {
            int surface = surfaceY(pos.getX(), pos.getZ());
            if (surface != -1 && pos.getY() >= surface) {
                entrancePos = pos;
                break;
            }
        }

        applyIndex = 0;
        torchDistance = 0;
        stairDirection = CARDINALS[random.nextInt(4)];
        phase = Phase.STAIR_APPLY;
    }

    private void abandonStairs(String reason) {
        HorrorMod129.LOGGER.info("Cave Pre-Miner: no stairs built (" + reason + ")");
        stairBlocks = new ArrayList<>();
        entrancePos = null;
        phase = Phase.FINISH;
    }

    private void stairApplyStep() {
        while (applyIndex < stairBlocks.size()) {
            if (overBudget()) {
                return;
            }
            BlockPos stairPos = stairBlocks.get(applyIndex);
            if (applyIndex > 0) {
                updateStairDirection(stairBlocks.get(applyIndex - 1), stairPos);
            }
            applyIndex++;

            if (!areaLoaded(stairPos)) {
                HorrorMod129.LOGGER.warn("Cave Pre-Miner: stair block " + stairPos + " is in an unloaded chunk, skipped");
                continue;
            }

            int surface = surfaceY(stairPos.getX(), stairPos.getZ());
            boolean atOrAboveSurface = surface != -1 && stairPos.getY() >= surface;

            BlockState stairState = world.getBlockState(stairPos);
            if ((stairState.isOf(Blocks.CAVE_AIR) || stairState.isOf(Blocks.AIR)) && !atOrAboveSurface) {
                world.setBlockState(stairPos, Blocks.COBBLESTONE.getDefaultState(), QUIET);
                world.setBlockState(stairPos.offset(stairDirection), Blocks.COBBLESTONE.getDefaultState(), QUIET);
            }

            if (atOrAboveSurface) {
                break; // surface reached: the stairs are done
            }

            for (int height = 1; height <= 3; height++) {
                BlockPos above = stairPos.up(height);
                if (above.getY() >= world.getTopY()) {
                    continue;
                }
                if (height == 1 && torchDistance == 8) {
                    TorchPlacer.placeTorch(world, above, random, player, QUIET);
                    torchDistance = 0;
                } else {
                    world.setBlockState(above, Blocks.AIR.getDefaultState());
                }
            }
            torchDistance++;
        }
        // Finished all stairs (or hit the surface)
        startEntrance();
    }

    /** On a turn, fill the outer corner with cobblestone so the stairs have a wall. */
    private void updateStairDirection(BlockPos previous, BlockPos current) {
        int dx = current.getX() - previous.getX();
        int dz = current.getZ() - previous.getZ();
        Direction detected;
        if (dz < 0) {
            detected = Direction.NORTH;
        } else if (dz > 0) {
            detected = Direction.SOUTH;
        } else if (dx > 0) {
            detected = Direction.EAST;
        } else {
            detected = Direction.WEST;
        }

        if (detected != stairDirection) {
            Direction old = stairDirection;
            stairDirection = detected;
            BlockPos cornerFill = current.offset(old);
            if (areaLoaded(current)) {
                BlockState cornerState = world.getBlockState(cornerFill);
                if (cornerState.isAir() || cornerState.isOf(Blocks.CAVE_AIR)) {
                    world.setBlockState(cornerFill, Blocks.COBBLESTONE.getDefaultState(), QUIET);
                }
            }
        }
    }

    // =====================================================================================
    // ENTRANCE: torches around the entrance, then a tall marker pillar
    // =====================================================================================

    private void startEntrance() {
        if (entrancePos == null) {
            phase = Phase.FINISH;
            return;
        }
        entranceTorchTarget = 5 + random.nextInt(4);
        entranceAttempts = 0;
        entranceTorchesPlaced = 0;
        entranceTorchPositions = new HashSet<>();
        phase = Phase.ENTRANCE_TORCHES;
    }

    private void entranceTorchesStep() {
        while (entranceTorchesPlaced < entranceTorchTarget && entranceAttempts < 30) {
            if (overBudget()) {
                return;
            }
            entranceAttempts++;

            BlockPos surfacePos = StructurePlacer.findSurfaceLocation(world, entrancePos, 2, 6);
            if (surfacePos == null) {
                continue;
            }
            boolean tooClose = false;
            for (BlockPos existing : entranceTorchPositions) {
                if (surfacePos.getSquaredDistance(existing) < 4) {
                    tooClose = true;
                    break;
                }
            }
            if (tooClose || !areaLoaded(surfacePos)) {
                continue;
            }

            BlockState current = world.getBlockState(surfacePos);
            BlockState below = world.getBlockState(surfacePos.down());
            if (current.isOf(Blocks.SNOW) || current.isReplaceable()) {
                world.setBlockState(surfacePos, Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
            }
            BlockPos target = surfacePos;
            if (below.isOf(Blocks.SNOW)) {
                world.setBlockState(surfacePos.down(), Blocks.AIR.getDefaultState(), Block.NOTIFY_ALL);
                target = surfacePos.down();
            }
            if (TorchPlacer.placeTorch(world, target, random, player, QUIET)) {
                entranceTorchPositions.add(target);
                entranceTorchesPlaced++;
            }
        }
        pillarStarted = false;
        phase = Phase.PILLAR;
    }

    private void pillarStep() {
        if (!pillarStarted) {
            pillarStarted = true;
            pillarBase = StructurePlacer.findSurfaceLocation(world, entrancePos, 2, 6);
            pillarHeight = 20 + random.nextInt(20);
            pillarIndex = 0;
            if (pillarBase == null) {
                phase = Phase.FINISH;
                return;
            }
        }

        while (pillarIndex < pillarHeight) {
            if (overBudget()) {
                return;
            }
            BlockPos pos = pillarBase.up(pillarIndex);
            if (!areaLoaded(pos) || LineOfSightUtils.isBlockRenderedOnScreen(player, pos, VIEW_DISTANCE)) {
                phase = Phase.FINISH; // seen (or unloaded): stop building, no lantern on a stump
                return;
            }
            world.setBlockState(pos, Blocks.COBBLESTONE.getDefaultState(), QUIET);
            pillarIndex++;
        }

        BlockPos top = pillarBase.up(pillarHeight);
        if (top.getY() < world.getTopY() && areaLoaded(top)
                && !LineOfSightUtils.isBlockRenderedOnScreen(player, top, VIEW_DISTANCE)) {
            world.setBlockState(top, Blocks.JACK_O_LANTERN.getDefaultState(), QUIET);
        }
        phase = Phase.FINISH;
    }

    // =====================================================================================
    // FINISH
    // =====================================================================================

    private void finish() {
        succeeded = true;
        HorrorModPersistentState state = HorrorModPersistentState.getServerState(world.getServer());
        state.addPositionToList("preminedCaveLocations", starterPos);

        HorrorMod129.LOGGER.info("Cave Pre-Miner: Mined " + oresMined + " ores, placed " + torchesPlaced
                + " torches, extra blocks placed: " + extraBlocksPlaced + ", stair length: " + stairLength
                + " (took " + ticksUsed + " ticks)");
        HorrorMod129.LOGGER.info("Successfully pre-mined a cave!");
        phase = Phase.DONE;
    }
}
