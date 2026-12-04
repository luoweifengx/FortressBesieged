package luowei.fortress_besieged.siege.goal;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.goal.Goal;
import net.minecraft.world.phys.Vec3;

import luowei.fortress_besieged.siege.SiegeCluster;
import luowei.fortress_besieged.siege.SiegeClusterState;
import luowei.fortress_besieged.siege.SiegeUnitRecord;
import luowei.fortress_besieged.siege.targeting.SiegeTargeting;

/** Squad members share the captain's target and only replan ordinary navigation when separated or stuck. */
public final class SiegeSquadFollowGoal extends Goal {
	private static final int REPATH_INTERVAL_TICKS = 10;
	private static final int STUCK_REPATH_TICKS = 40;
	private static final double FORMATION_HOLD_DISTANCE_SQ = 9.0D;
	private static final double CATCH_UP_DISTANCE_SQ = 144.0D;
	private static final double PROGRESS_EPSILON_SQ = 0.25D;
	private static final double FOLLOW_SPEED = 1.1D;
	private static final double CATCH_UP_SPEED = 1.25D;

	private final Mob mob;
	private final SiegeCluster cluster;
	private int repathCooldown;
	private int stuckTicks;
	private double lastLeaderDistanceSq = Double.MAX_VALUE;

	public SiegeSquadFollowGoal(Mob mob, SiegeCluster cluster) {
		this.mob = mob;
		this.cluster = cluster;
		setFlags(SiegeAiHelper.moveLookFlags());
	}

	@Override
	public boolean requiresUpdateEveryTick() {
		return true;
	}

	@Override
	public boolean canUse() {
		SiegeUnitRecord record = cluster.getUnit(mob);
		return !cluster.isDisbanded()
				&& mob.isAlive()
				&& record != null
				&& !cluster.isPlacementYielding(mob)
				&& !record.hasGuideRetaliationPending()
				&& !record.isGuideRetreating()
				&& !cluster.isSquadLeader(mob)
				&& cluster.getSquadLeaderRecord(record) != null;
	}

	@Override
	public boolean canContinueToUse() {
		return canUse();
	}

	@Override
	public void start() {
		repathCooldown = 0;
		stuckTicks = 0;
		lastLeaderDistanceSq = Double.MAX_VALUE;
	}

	@Override
	public void tick() {
		Mob leader = cluster.getSquadLeader(mob);
		SiegeUnitRecord memberRecord = cluster.getUnit(mob);
		SiegeUnitRecord leaderRecord = cluster.getSquadLeaderRecord(memberRecord);
		if (leader == null || leaderRecord == null) {
			mob.setTarget(null);
			mob.getNavigation().stop();
			return;
		}

		LivingEntity sharedTarget = cluster.resolveChaseTarget(cluster.getLevel(), leaderRecord);
		if (sharedTarget != null
				&& (cluster.getState() == SiegeClusterState.FREE
						? SiegeTargeting.isValidAttackTarget(sharedTarget)
						: SiegeTargeting.isGuard(sharedTarget))) {
			mob.setTarget(sharedTarget);
		} else {
			mob.setTarget(null);
		}

		double leaderDistanceSq = mob.distanceToSqr(leader);
		if (leaderDistanceSq >= lastLeaderDistanceSq - PROGRESS_EPSILON_SQ) {
			stuckTicks++;
		} else {
			stuckTicks = 0;
		}
		lastLeaderDistanceSq = leaderDistanceSq;

		if (leaderDistanceSq <= FORMATION_HOLD_DISTANCE_SQ) {
			mob.getNavigation().stop();
			repathCooldown = 0;
			stuckTicks = 0;
			return;
		}

		if (repathCooldown > 0) {
			repathCooldown--;
		}
		boolean catchUp = leaderDistanceSq >= CATCH_UP_DISTANCE_SQ;
		if (repathCooldown == 0 || mob.getNavigation().isDone() || stuckTicks >= STUCK_REPATH_TICKS) {
			Vec3 destination = cluster.separateMovementTarget(
					mob,
					formationPoint(leader, memberRecord.getSquadSlot()));
			mob.getLookControl().setLookAt(destination.x, destination.y, destination.z);
			mob.getNavigation().moveTo(destination.x, destination.y, destination.z,
					catchUp ? CATCH_UP_SPEED : FOLLOW_SPEED);
			repathCooldown = REPATH_INTERVAL_TICKS;
			stuckTicks = 0;
		}
	}

	@Override
	public void stop() {
		mob.setTarget(null);
		mob.getNavigation().stop();
	}

	private static Vec3 formationPoint(Entity leader, int slot) {
		int member = Math.max(0, slot - 1);
		int row = member / 2;
		double side = member % 2 == 0 ? -1.0D : 1.0D;
		Vec3 forward = leader.getDeltaMovement().horizontalDistanceSqr() > 0.01D
				? leader.getDeltaMovement().multiply(1.0D, 0.0D, 1.0D).normalize()
				: leader.getLookAngle().multiply(1.0D, 0.0D, 1.0D).normalize();
		if (forward.lengthSqr() < 1.0E-6D) {
			forward = new Vec3(0.0D, 0.0D, 1.0D);
		}
		Vec3 right = new Vec3(-forward.z, 0.0D, forward.x);
		double behind = 2.0D + row * 1.5D;
		double lateral = row == 0 ? 1.25D : 1.5D;
		Vec3 offset = forward.scale(-behind).add(right.scale(side * lateral));
		return new Vec3(
				leader.getX() + offset.x,
				leader.getY(),
				leader.getZ() + offset.z);
	}
}
