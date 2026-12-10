package horror.blueice129.feature;

import horror.blueice129.HorrorMod129;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

/**
 * Pre-mines a cave near a player: ores taken, torches lit, stairs cut up to the surface.
 * <p>
 * All the work runs on the server thread, a few milliseconds per tick (see {@link CavePreMineJob}).
 * Only one cave is mined at a time.
 */
public class CavePreMiner {

    /** Skip a tick's slice when the server is already struggling (average tick time in ms). */
    private static final float MAX_AVERAGE_TICK_MS = 40.0f;

    private static CavePreMineJob activeJob = null;

    /** Registers the per-tick driver. Call once during mod initialization. */
    public static void register() {
        ServerTickEvents.END_SERVER_TICK.register(CavePreMiner::onServerTick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> activeJob = null);
    }

    /**
     * Starts pre-mining a cave near the player. The work is spread over the following ticks.
     *
     * @return false if it could not start (a cave is already being mined, or bad arguments)
     */
    public static boolean preMineCave(World world, BlockPos playerPos, PlayerEntity player) {
        if (!(world instanceof ServerWorld serverWorld) || !(player instanceof ServerPlayerEntity serverPlayer)) {
            return false;
        }
        if (activeJob != null) {
            HorrorMod129.LOGGER.info("Cave Pre-Miner: already running, ignoring new request");
            return false;
        }
        activeJob = new CavePreMineJob(serverWorld, playerPos, serverPlayer);
        HorrorMod129.LOGGER.info("Cave Pre-Miner: started for " + player.getName().getString());
        return true;
    }

    public static boolean isRunning() {
        return activeJob != null;
    }

    private static void onServerTick(MinecraftServer server) {
        if (activeJob == null) {
            return;
        }
        if (server.getTickTime() > MAX_AVERAGE_TICK_MS) {
            return; // let the server catch up
        }
        if (activeJob.step()) {
            activeJob = null;
        }
    }
}
