package horror.blueice129.entity.goals.basic;

import horror.blueice129.entity.Blueice129Entity;
import horror.blueice129.entity.goals.BaseBlueice129Goal;
import net.minecraft.entity.ai.goal.Goal;
import net.minecraft.entity.player.PlayerEntity;
import net.minecraft.util.math.MathHelper;

import java.util.EnumSet;

/**
 * Goal for the STARING state: stand perfectly still and keep the whole body, head and pitch
 * locked onto the nearest player.
 */
public class StareAtPlayerGoal extends BaseBlueice129Goal {

    private static final double RANGE = 160.0;

    public StareAtPlayerGoal(Blueice129Entity entity) {
        super(entity);
        this.setControls(EnumSet.of(Goal.Control.LOOK, Goal.Control.MOVE, Goal.Control.JUMP));
    }

    @Override
    protected boolean shouldStart() {
        return isInState(Blueice129Entity.EntityState.STARING);
    }

    @Override
    protected boolean shouldKeepRunning() {
        return isInState(Blueice129Entity.EntityState.STARING);
    }

    @Override
    public void tick() {
        entity.getNavigation().stop();

        PlayerEntity target = entity.getWorld().getClosestPlayer(entity, RANGE);
        if (target == null) {
            return;
        }

        // Snap the head onto the player's eyes in one tick (LookControl does head + pitch)...
        entity.getLookControl().lookAt(target.getX(), target.getEyeY(), target.getZ(), 360.0F, 360.0F);

        // ...and turn the body too. Blueice129's body never turns by itself (see BodyControlMixin).
        double dx = target.getX() - entity.getX();
        double dz = target.getZ() - entity.getZ();
        float yaw = (float) (MathHelper.atan2(dz, dx) * (180.0 / Math.PI)) - 90.0F;
        entity.setBodyYaw(yaw);
    }
}
