package io.github.dmitrymdd.iceslabs.mixin;

import io.github.dmitrymdd.iceslabs.ModBlocks;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lets boats climb onto ice slabs.
 * <p>
 * Boats normally have a step height of 0. We raise it only when an ice slab lies inside the area
 * the boat sweeps during the current move() call AND the slab's top is a climbable step above the
 * boat's bottom. Slabs behind the boat or under it do not count, so a boat riding on ice slabs
 * cannot step onto other blocks.
 * <p>
 * The sweep uses the vector passed to move(), not getDeltaMovement(): on the server a
 * player-driven boat is moved by the client's packets with move(PLAYER, delta) while its
 * deltaMovement stays zero.
 * <p>
 * Vanilla steps up at most once per move() call. A fast boat (blue ice: about 3.6 blocks per tick)
 * crosses several slab steps in one tick, climbs the first one, hits the next face and stops dead.
 * So when a long move meets an ice slab, we split it into pieces of at most 0.5 blocks, each of
 * which can step up on its own. Only the side that simulates the boat splits; the server replaying a
 * driver's move keeps vanilla's single move (see iceslabs$beforeMove).
 */
@Mixin(Entity.class)
public abstract class BoatStepUpMixin {

	@Unique
	private static final float ICESLABS_STEP_HEIGHT = 0.6f;

	/** Longest horizontal piece of a split move: shorter than one slab step, so a piece meets at most one face. */
	@Unique
	private static final double ICESLABS_MAX_SUB_MOVE = 0.5;

	/** The movement of the move() call in progress, or null outside move(). */
	@Unique
	private Vec3 iceslabs$movement;

	@Unique
	private boolean iceslabs$subMoving;

	@Shadow
	public boolean noPhysics;

	@Shadow
	public boolean horizontalCollision;

	@Shadow
	protected Vec3 stuckSpeedMultiplier;

	@Shadow
	public abstract void move(MoverType moverType, Vec3 delta);

	@Shadow
	public abstract Vec3 getDeltaMovement();

	@Shadow
	public abstract void setDeltaMovement(Vec3 deltaMovement);

	@Shadow
	protected abstract float getBlockSpeedFactor();

	@Inject(method = "move", at = @At("HEAD"), cancellable = true)
	private void iceslabs$beforeMove(MoverType moverType, Vec3 delta, CallbackInfo ci) {
		if (!((Object) this instanceof AbstractBoat boat)) {
			return;
		}
		this.iceslabs$movement = delta;

		// Split only where the boat simulates itself (SELF): on the driver's client, or on the server for a
		// boat nobody drives. A PLAYER move is the server replaying a path the client already resolved, and
		// one vanilla move() reproduces it: it applies the climb (y) first, then the horizontal part. Split
		// pieces would lose onGround after the first upward piece, could not step any more and fall short,
		// and the server would reject the move ("moved wrongly") and snap the boat back.
		if (this.iceslabs$subMoving || this.noPhysics
				|| moverType != MoverType.SELF
				// cobwebs and the like scale the whole move once; leave that to vanilla
				|| this.stuckSpeedMultiplier.lengthSqr() > 1.0E-7) {
			return;
		}

		double length = delta.horizontalDistance();
		if (length <= ICESLABS_MAX_SUB_MOVE || !iceslabs$hasIceSlabStep(boat, delta)) {
			return;
		}

		int pieces = Mth.ceil(length / ICESLABS_MAX_SUB_MOVE);
		Vec3 piece = delta.scale(1.0 / pieces);
		this.iceslabs$subMoving = true;
		try {
			for (int i = 0; i < pieces; i++) {
				this.move(moverType, piece);
				if (this.horizontalCollision) {
					break; // blocked: drop the rest of the move, as vanilla would
				}
			}
		} finally {
			this.iceslabs$subMoving = false;
			this.iceslabs$movement = null;
		}

		// getBlockSpeedFactor() returned 1 for the pieces; apply the real factor once, like a single vanilla move()
		float speedFactor = this.getBlockSpeedFactor();
		this.setDeltaMovement(this.getDeltaMovement().multiply(speedFactor, 1.0, speedFactor));
		ci.cancel();
	}

	@Inject(method = "move", at = @At("RETURN"))
	private void iceslabs$afterMove(MoverType moverType, Vec3 delta, CallbackInfo ci) {
		this.iceslabs$movement = null;
	}

	@Inject(method = "getBlockSpeedFactor", at = @At("HEAD"), cancellable = true)
	private void iceslabs$noSpeedFactorPerPiece(CallbackInfoReturnable<Float> cir) {
		if (this.iceslabs$subMoving) {
			cir.setReturnValue(1.0f);
		}
	}

	@Inject(method = "maxUpStep", at = @At("HEAD"), cancellable = true)
	private void iceslabs$climbIceSlabs(CallbackInfoReturnable<Float> cir) {
		if (!((Object) this instanceof AbstractBoat boat)) {
			return;
		}
		Vec3 motion = this.iceslabs$movement != null ? this.iceslabs$movement : boat.getDeltaMovement();
		if (iceslabs$hasIceSlabStep(boat, motion)) {
			cir.setReturnValue(ICESLABS_STEP_HEIGHT);
		}
	}

	/** True if an ice slab whose top is a climbable step above the boat's bottom lies in the area swept by motion. */
	@Unique
	private static boolean iceslabs$hasIceSlabStep(AbstractBoat boat, Vec3 motion) {
		if (motion.horizontalDistanceSqr() < 1.0E-6) {
			return false;
		}

		AABB box = boat.getBoundingBox();
		AABB swept = box.expandTowards(motion.x, 0.0, motion.z).inflate(0.05, 0.0, 0.05);
		double bottom = box.minY;

		int minX = Mth.floor(swept.minX);
		int maxX = Mth.floor(swept.maxX);
		int minZ = Mth.floor(swept.minZ);
		int maxZ = Mth.floor(swept.maxZ);
		int minY = Mth.floor(bottom + 1.0E-3);
		int maxY = Mth.floor(bottom + ICESLABS_STEP_HEIGHT);

		Level level = boat.level();
		BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

		for (int y = minY; y <= maxY; y++) {
			for (int x = minX; x <= maxX; x++) {
				for (int z = minZ; z <= maxZ; z++) {
					BlockState state = level.getBlockState(pos.set(x, y, z));
					if (!ModBlocks.isIceSlab(state)) {
						continue;
					}
					double top = y + (state.getValue(SlabBlock.TYPE) == SlabType.BOTTOM ? 0.5 : 1.0);
					double rise = top - bottom;
					if (rise > 1.0E-3 && rise <= ICESLABS_STEP_HEIGHT) {
						return true;
					}
				}
			}
		}
		return false;
	}
}
