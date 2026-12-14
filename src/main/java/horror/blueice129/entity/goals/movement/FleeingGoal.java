package horror.blueice129.entity.goals.movement;
import horror.blueice129.HorrorMod129;
import horror.blueice129.entity.Blueice129Entity;
import horror.blueice129.entity.goals.BaseBlueice129Goal;
import net.minecraft.entity.ai.goal.Goal;
import net.minecraft.entity.player.PlayerEntity;
import java.util.EnumSet;


/**
 * Goal that makes the entity flee from the player, occasionally looking back.
 * <p>
 * On start it picks a random destination on the far side of the entity (up to
 * {@value #MAX_DESTINATION_ANGLE_DEGREES} degrees either side of directly away from the player) and runs towards
 * it, so it looks like it is heading for a specific place instead of just backing straight off. Once
 * it gets there it picks a new destination further out.
 */
public class FleeingGoal extends BaseBlueice129Goal {
    private PlayerEntity targetPlayer;
    private int fleeTime;
    private int playerRefreshCooldown = 0;

    /** Where we are running to (x/z only). */
    private double destX;
    private double destZ;
    private boolean hasDestination = false;

    /** Goal run time: 10 to 20 seconds. */
    private static final int MIN_FLEE_TICKS = 20 * 10;
    private static final int EXTRA_FLEE_TICKS = 20 * 10;

    /** Destination is picked this far from the entity... */
    private static final double MIN_DESTINATION_DISTANCE = 40.0;
    private static final double MAX_DESTINATION_DISTANCE = 90.0;
    /** ...within this many degrees either side of directly away from the player. */
    static final int MAX_DESTINATION_ANGLE_DEGREES = 80;
    /** Considered arrived when this close (blocks). */
    private static final double ARRIVE_DISTANCE = 6.0;

    /** Each tick we path to a point this far along the line to the destination. */
    private static final double FLEE_STEP = 10.0;
    /** If that exact line has no path, fan out up to this far either side of it. */
    private static final double MAX_DETOUR_DEGREES = 75.0;

    public FleeingGoal(Blueice129Entity entity) {
        super(entity);
        this.setControls(EnumSet.of(Goal.Control.MOVE, Goal.Control.LOOK, Goal.Control.JUMP));
    }

    @Override
    protected boolean shouldStart() {
        return isInState(Blueice129Entity.EntityState.FLEEING);
    }

    @Override
    protected boolean shouldKeepRunning() {
        // Refresh the closest player only every 20 ticks (once per second)
        if (playerRefreshCooldown <= 0) {
            targetPlayer = findPlayer();
            playerRefreshCooldown = 20;
        } else {
            playerRefreshCooldown--;
        }
        return fleeTime > 0 && isInState(Blueice129Entity.EntityState.FLEEING) && targetPlayer != null;
    }

    @Override
    public void tick() {
        fleeTime--;

        if (targetPlayer != null) {
            // Pick a new destination if we have none or have reached it
            if (!hasDestination || horizontalDistanceTo(destX, destZ) < ARRIVE_DISTANCE) {
                pickDestination();
            }
            moveTowardDestination();
        }

        // Occasionally look back at player
        if (entity.getRandom().nextFloat() < 0.05F && targetPlayer != null) {
            entity.getLookControl().lookAt(targetPlayer, 30.0F, 30.0F);
        }
    }

    @Override
    protected void onStart() {
        fleeTime = MIN_FLEE_TICKS + entity.getRandom().nextInt(EXTRA_FLEE_TICKS);
        targetPlayer = findPlayer();
        playerRefreshCooldown = 0;
        hasDestination = false;
    }

    /**
     * Pick a random spot 40-90 blocks away, up to 80 degrees off the direction directly away from the
     * player. The bearing is skewed towards "directly away" (rarely at the extreme edges) but differs
     * every time.
     */
    private void pickDestination() {
        double dx = entity.getX() - targetPlayer.getX();
        double dz = entity.getZ() - targetPlayer.getZ();
        double awayAngle;
        if (dx * dx + dz * dz < 1.0e-6) {
            awayAngle = entity.getRandom().nextDouble() * Math.PI * 2; // standing on the player
        } else {
            awayAngle = Math.atan2(dz, dx);
        }

        // Sum of two uniform rolls: triangular distribution in [-1, 1]
        double offset = (entity.getRandom().nextDouble() + entity.getRandom().nextDouble() - 1.0)
                * Math.toRadians(MAX_DESTINATION_ANGLE_DEGREES);
        double angle = awayAngle + offset;
        double distance = MIN_DESTINATION_DISTANCE
                + entity.getRandom().nextDouble() * (MAX_DESTINATION_DISTANCE - MIN_DESTINATION_DISTANCE);

        destX = entity.getX() + Math.cos(angle) * distance;
        destZ = entity.getZ() + Math.sin(angle) * distance;
        hasDestination = true;
    }

    /**
     * Move along the line to the destination. If the navigation can't path that way (cliff, water,
     * wall), fan out to either side until it can (startMovingTo returns false when there is no path).
     */
    private void moveTowardDestination() {
        double toDestAngle = Math.atan2(destZ - entity.getZ(), destX - entity.getX());
        double stepDegrees = MAX_DETOUR_DEGREES / 5.0;

        for (int step = 0; step <= 5; step++) {
            for (int sign = 1; sign >= -1; sign -= 2) {
                if (step == 0 && sign == -1) {
                    continue; // straight ahead only once
                }
                double angle = toDestAngle + Math.toRadians(sign * step * stepDegrees);
                double x = entity.getX() + Math.cos(angle) * FLEE_STEP;
                double z = entity.getZ() + Math.sin(angle) * FLEE_STEP;
                // Speed multiplier 1.0: SpeedBoostGoal handles the speed increase
                if (entity.getNavigation().startMovingTo(x, entity.getY(), z, 1.0)) {
                    return;
                }
            }
        }

        // Boxed in this way: give up on this destination, pick another next tick
        HorrorMod129.LOGGER.info("FleeingGoal: no path towards destination at {}, picking another",
                entity.getBlockPos());
        hasDestination = false;
    }

    private double horizontalDistanceTo(double x, double z) {
        double dx = x - entity.getX();
        double dz = z - entity.getZ();
        return Math.sqrt(dx * dx + dz * dz);
    }

    /** Closest player in the world, no distance limit. */
    private PlayerEntity findPlayer() {
        return entity.getWorld().getClosestPlayer(entity.getX(), entity.getY(), entity.getZ(), -1.0, false);
    }
}
