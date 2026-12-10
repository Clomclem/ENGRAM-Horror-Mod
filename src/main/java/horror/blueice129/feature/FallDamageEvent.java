package horror.blueice129.feature;

import horror.blueice129.utils.PlayerUtils;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.sound.SoundCategory;
import net.minecraft.sound.SoundEvents;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

public class FallDamageEvent {

    public static boolean triggerEvent(PlayerEntity player) {
        // returns true if player is inside a building, and is within a ui
        boolean isInsideHouse = PlayerUtils.isPlayerInsideHouseOrStructure(player);
        boolean isInUI = PlayerUtils.isPlayerInUI(player);
        BlockPos suitableFallSpot = findSuitableFallSpot(player);
        if (isInsideHouse && isInUI && suitableFallSpot != null) {
            // play fall sound
            playFallSound(player, suitableFallSpot);
            // place water block and make sure its updated so it flows
            player.getWorld().setBlockState(suitableFallSpot, net.minecraft.block.Blocks.WATER.getDefaultState());
            return true;

        }
        return false;
    }

    /** The player is "inside" a room, so a wall should be close. Give up past this many blocks. */
    private static final int MAX_WALL_DISTANCE = 48;

    /**
     * Air in a loaded chunk. Reading an unloaded chunk makes the server thread load (or generate) it
     * and wait, which froze the game for 40+ seconds when this scanned outwards through open sky.
     */
    private static boolean isLoadedAir(World world, BlockPos pos) {
        return world.isChunkLoaded(pos) && world.isAir(pos);
    }

    private static BlockPos findSuitableFallSpot(PlayerEntity player) {
        World world = player.getWorld();
        for (int i = 0; i < 3; i++) {
            String[] cardinalDirections = { "N", "E", "S", "W" };
            // pick a random cardinal direction
            String randomDirection = cardinalDirections[(int) (Math.random() * cardinalDirections.length)];
            // get the player's current position
            BlockPos playerPos = player.getBlockPos();
            // loop in dir until wall, then go 2 more blocks in that direction
            BlockPos checkPos = playerPos;
            int steps = 0;
            while (steps < MAX_WALL_DISTANCE && isLoadedAir(world, checkPos)) {
                checkPos = PlayerUtils.getRelativeBlockPos(checkPos, randomDirection);
                steps++;
            }
            if (steps >= MAX_WALL_DISTANCE) {
                continue; // open space, no wall in this direction
            }
            checkPos = PlayerUtils.getRelativeBlockPos(checkPos, randomDirection);
            checkPos = PlayerUtils.getRelativeBlockPos(checkPos, randomDirection);
            // get ground position below checkPos if it's air, if not, just loop again
            if (isLoadedAir(world, checkPos)) {
                while (checkPos.getY() > world.getBottomY() && isLoadedAir(world, checkPos)) {
                    checkPos = checkPos.down();
                }
                if (checkPos.getY() <= world.getBottomY()) {
                    continue; // no ground
                }
                return checkPos.up(); // return the block above the ground
            }
        }
        return null; // no suitable spot found after 3 tries
    }

private static void playFallSound(PlayerEntity player, BlockPos pos) {
        var world = player.getWorld();
        var blockState = world.getBlockState(pos);
        var fallSound = blockState.getSoundGroup().getFallSound();
        var damageSound = SoundEvents.ENTITY_PLAYER_HURT;
        
        float volume = 2.5f;
        float pitch = 0.8f + world.getRandom().nextFloat() * 0.3f;
        
        world.playSound(
            null,
            pos,
            fallSound,
            SoundCategory.BLOCKS,
            volume,
            pitch
        );
        // also play player damage sound
        world.playSound(
            null,
            pos,
            damageSound,
            SoundCategory.PLAYERS,
            volume-1.0f,
            pitch
        );
        // also play water bucket place sound
        world.playSound(
            null,
            pos,
            SoundEvents.ITEM_BUCKET_EMPTY,
            SoundCategory.BLOCKS,
            volume-1.5f,
            pitch
        );
    }

}
