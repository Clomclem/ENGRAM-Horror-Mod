package horror.blueice129.scheduler;

import horror.blueice129.HorrorMod129;
import horror.blueice129.config.ConfigManager;
import horror.blueice129.config.ModConfig;
import horror.blueice129.entity.Blueice129Entity;
import horror.blueice129.utils.ChunkLoadedUtils;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.BlockState;
import net.minecraft.entity.Entity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.hit.HitResult;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.Direction;
import net.minecraft.util.math.Vec3d;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.RaycastContext;
import net.minecraft.world.World;

/**
 * Every second, rolls a chance to place an engram (the Blueice129 entity) at a spot that has a
 * clear line of sight to the player and sits at least a configured distance away. The engram stares
 * at the player until they come within {@link Blueice129Entity#STARE_FLEE_DISTANCE} blocks.
 */
public class StalkerSpawnScheduler {
    private static final Random RANDOM = Random.create();

    private static final int TICKS_PER_ROLL = 20; // once per second
    private static final int SPOT_ATTEMPTS = 12; // random directions tried per spawn
    private static final double MIN_ANGLE_FROM_LAST = Math.toRadians(45); // keep away from the last bearing
    private static Double lastSpawnAngle = null; // bearing (from the player) of the previous spawn
    private static final int DISTANCE_SPREAD = 20; // spawn distance is min..min+spread
    private static final int VERTICAL_SEARCH = 16; // blocks above/below the player scanned for ground
    private static final double EYE_HEIGHT = 1.62;
    private static final double BODY_HEIGHT = 0.9;

    public static final double STALKER_SPAWN_CHANCE = 0.02;

    // Must be max 60, since after that entities don't get rendered
    public static final int STALKER_MIN_SPAWN_DISTANCE = 50;

    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(StalkerSpawnScheduler::onServerTick);
        HorrorMod129.LOGGER.info("Registered StalkerSpawnScheduler");
    }

    private static void onServerTick(MinecraftServer server) {
        if (server.getTicks() % TICKS_PER_ROLL != 0) {
            return;
        }

        for (ServerPlayerEntity player : server.getPlayerManager().getPlayerList()) {
            if (RANDOM.nextDouble() < STALKER_SPAWN_CHANCE) {
                trySpawnFor(player);
            }
        }
    }

    /**
     * Tries to place an engram in view of the player.
     *
     * @return the spawn position, or null if nothing was spawned
     */
    public static BlockPos trySpawnFor(ServerPlayerEntity player) {
        ServerWorld world = player.getServerWorld();
        if (world.getRegistryKey() != World.OVERWORLD || player.isSpectator() || !player.isAlive()) {
            return null;
        }
        // Only one Blueice129 can exist at a time
        if (!Blueice129Entity.canSpawn(world)) {
            return null;
        }

        BlockPos spot = findSpot(world, player, STALKER_MIN_SPAWN_DISTANCE);
        if (spot == null) {
            HorrorMod129.LOGGER.info("Engram: no spot with line of sight found for {}",
                    player.getName().getString());
            return null;
        }

        boolean spawned = Blueice129SpawnScheduler.spawnEntity(world, spot, world.getServer(), player.getEyePos(),
                Blueice129Entity.EntityState.STARING);
        return spawned ? spot : null;
    }

    /**
     * Finds a standable position at least {@code minDistance} blocks (horizontally) from the player,
     * up to {@link #DISTANCE_SPREAD} further, that has a clear line of sight to the player's eyes.
     */
    private static BlockPos findSpot(ServerWorld world, ServerPlayerEntity player, int minDistance) {
        Vec3d playerEyes = player.getEyePos();
        BlockPos playerPos = player.getBlockPos();

        for (int attempt = 0; attempt < SPOT_ATTEMPTS; attempt++) {
            double angle = RANDOM.nextDouble() * 2 * Math.PI;
            // Don't show up in the same direction as last time, so the player can't learn a pattern
            if (lastSpawnAngle != null && angularDifference(angle, lastSpawnAngle) < MIN_ANGLE_FROM_LAST) {
                continue;
            }
            int distance = minDistance + RANDOM.nextInt(DISTANCE_SPREAD + 1);
            int x = playerPos.getX() + (int) Math.round(Math.cos(angle) * distance);
            int z = playerPos.getZ() + (int) Math.round(Math.sin(angle) * distance);

            if (!ChunkLoadedUtils.isChunkLoadedAt(world, new BlockPos(x, playerPos.getY(), z))) {
                continue;
            }

            // Scan outwards from the player's height so hills, caves and flat ground all work
            for (int offset = 0; offset <= VERTICAL_SEARCH; offset++) {
                for (int sign = (offset == 0 ? 1 : -1); sign <= 1; sign += 2) {
                    BlockPos feet = new BlockPos(x, playerPos.getY() + offset * sign, z);
                    if (world.isOutOfHeightLimit(feet) || !canStandAt(world, feet)) {
                        continue;
                    }
                    if (hasClearView(world, feet, playerEyes, player)) {
                        lastSpawnAngle = angle;
                        return feet;
                    }
                }
            }
        }
        return null;
    }

    /** Smallest angle (radians, 0..PI) between two bearings. */
    private static double angularDifference(double a, double b) {
        double diff = Math.abs(a - b) % (2 * Math.PI);
        return diff > Math.PI ? 2 * Math.PI - diff : diff;
    }

    private static boolean canStandAt(ServerWorld world, BlockPos feet) {
        BlockPos below = feet.down();
        BlockState ground = world.getBlockState(below);
        if (!ground.isSideSolidFullSquare(world, below, Direction.UP) || !ground.getFluidState().isEmpty()) {
            return false;
        }
        Box body = new Box(feet.getX() + 0.2, feet.getY(), feet.getZ() + 0.2,
                feet.getX() + 0.8, feet.getY() + 1.8, feet.getZ() + 0.8);
        return world.isSpaceEmpty(body) && !world.containsFluid(body);
    }

    /** Both the head and the torso must see the player's eyes, so it is not just peeking over cover. */
    private static boolean hasClearView(ServerWorld world, BlockPos feet, Vec3d playerEyes, Entity context) {
        double x = feet.getX() + 0.5;
        double z = feet.getZ() + 0.5;
        return rayIsClear(world, new Vec3d(x, feet.getY() + EYE_HEIGHT, z), playerEyes, context)
                && rayIsClear(world, new Vec3d(x, feet.getY() + BODY_HEIGHT, z), playerEyes, context);
    }

    private static boolean rayIsClear(ServerWorld world, Vec3d from, Vec3d to, Entity context) {
        return world.raycast(new RaycastContext(from, to, RaycastContext.ShapeType.COLLIDER,
                RaycastContext.FluidHandling.NONE, context)).getType() == HitResult.Type.MISS;
    }
}
