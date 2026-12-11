package horror.blueice129.scheduler;

import horror.blueice129.HorrorMod129;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerBlockEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.block.entity.BlockEntity;
import net.minecraft.block.entity.ChestBlockEntity;
import net.minecraft.item.ItemStack;
import net.minecraft.item.Items;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerPlayerEntity;
import net.minecraft.server.world.ServerWorld;
import net.minecraft.text.Text;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.random.Random;
import net.minecraft.world.chunk.WorldChunk;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Occasionally hides a paper note in a chest (and removes a few items) when the chest loads.
 * <p>
 * The chest is NOT touched inside the load event. That event fires while its chunk is still being
 * loaded, and reading a chest's inventory can generate loot, which marks the chunk dirty, which asks
 * the chunk manager for the very chunk that is mid-load. The server thread then waits for itself
 * forever (the watchdog reported a 40+ second tick). Instead the chest is queued and handled on a
 * later tick, once its chunk is fully loaded.
 */
public class PaperNotesScheduler {

    private static final Random rand = Random.create();

    public static final double CHEST_MESSAGE_CHANCE = 0.2;

    /** Ticks to wait for a chest's chunk to finish loading before giving up on it. */
    private static final int MAX_WAIT_TICKS = 200;
    private static final int MAX_PER_TICK = 20;

    private static final class Pending {
        final ServerWorld world;
        final BlockPos pos;
        int waited = 0;

        Pending(ServerWorld world, BlockPos pos) {
            this.world = world;
            this.pos = pos;
        }
    }

    private static final ConcurrentLinkedQueue<Pending> QUEUE = new ConcurrentLinkedQueue<>();

    public static void register() {
        ServerBlockEntityEvents.BLOCK_ENTITY_LOAD.register(PaperNotesScheduler::onBlockEntityLoad);
        ServerTickEvents.END_SERVER_TICK.register(PaperNotesScheduler::onServerTick);
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> QUEUE.clear());
        HorrorMod129.LOGGER.info("Registered PaperNotesScheduler");
    }

    /** Only remember the chest here. Do not touch its inventory or ask for chunks. */
    private static void onBlockEntityLoad(BlockEntity blockEntity, ServerWorld world) {
        if (blockEntity instanceof ChestBlockEntity && rand.nextDouble() < CHEST_MESSAGE_CHANCE) {
            QUEUE.add(new Pending(world, blockEntity.getPos().toImmutable()));
        }
    }

    private static void onServerTick(MinecraftServer server) {
        int handled = 0;
        Iterator<Pending> iterator = QUEUE.iterator();
        while (iterator.hasNext() && handled < MAX_PER_TICK) {
            Pending pending = iterator.next();

            // Fetch only if the chunk is already fully loaded (never blocks, never loads)
            WorldChunk chunk = pending.world.getChunkManager().getWorldChunk(pending.pos.getX() >> 4,
                    pending.pos.getZ() >> 4);
            if (chunk == null) {
                if (++pending.waited > MAX_WAIT_TICKS) {
                    iterator.remove();
                }
                continue;
            }

            iterator.remove();
            handled++;

            boolean tooClose = false;
            for (ServerPlayerEntity e : server.getPlayerManager().getPlayerList()) {
                if (e.getPos().distanceTo(pending.pos.toCenterPos()) < 10.0) {
                    tooClose = true;
                }
            }
            if (chunk.getBlockEntity(pending.pos) instanceof ChestBlockEntity chest && !tooClose) {
                hideNote(chest);
            }
        }
    }

    private static void hideNote(ChestBlockEntity chest) {
        ArrayList<Integer> emptySlots = new ArrayList<>();
        for (int i = 0; i < chest.size(); i++) {
            ItemStack stack = chest.getStack(i);
            if (!stack.isEmpty() && rand.nextDouble() < 0.1) {
                chest.setStack(i, ItemStack.EMPTY);
            } else {
                emptySlots.add(i);
            }
        }
        if (emptySlots.isEmpty()) {
            return;
        }

        final int messageAmount = 10;

        ItemStack notePaper = new ItemStack(Items.PAPER)
                .setCustomName(Text.translatable("engram.paper.message." + rand.nextBetween(1, messageAmount)));
        chest.setStack(emptySlots.get(rand.nextInt(emptySlots.size())), notePaper);
    }
}
