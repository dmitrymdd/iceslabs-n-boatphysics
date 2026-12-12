package io.github.dmitrymdd.iceslabs.mixin;

import io.github.dmitrymdd.iceslabs.ModBlocks;
import net.minecraft.block.BlockState;
import net.minecraft.block.SlabBlock;
import net.minecraft.block.enums.SlabType;
import net.minecraft.entity.Entity;
import net.minecraft.entity.MovementType;
import net.minecraft.entity.vehicle.AbstractBoatEntity;
import net.minecraft.util.math.BlockPos;
import net.minecraft.util.math.Box;
import net.minecraft.util.math.MathHelper;
import net.minecraft.util.math.Vec3d;
import net.minecraft.world.World;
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
 * The sweep uses the vector passed to move(), not getVelocity(): on the server a
 * player-driven boat is moved by the client's packets with move(PLAYER, movement) while its
 * velocity stays zero.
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
	private Vec3d iceslabs$movement;

	@Unique
	private boolean iceslabs$subMoving;

	@Shadow
	public boolean noClip;

	@Shadow
	public boolean horizontalCollision;

	@Shadow
	protected Vec3d movementMultiplier;

	@Shadow
	public abstract void move(MovementType type, Vec3d movement);

	@Shadow
	public abstract Vec3d getVelocity();

	@Shadow
	public abstract void setVelocity(Vec3d velocity);

	@Shadow
	protected abstract float getVelocityMultiplier();

	@Inject(method = "move", at = @At("HEAD"), cancellable = true)
	private void iceslabs$beforeMove(MovementType moverType, Vec3d delta, CallbackInfo ci) {
		if (!((Object) this instanceof AbstractBoatEntity boat)) {
			return;
		}
		this.iceslabs$movement = delta;

		// Split only where the boat simulates itself (SELF): on the driver's client, or on the server for a
		// boat nobody drives. A PLAYER move is the server replaying a path the client already resolved, and
		// one vanilla move() reproduces it: it applies the climb (y) first, then the horizontal part. Split
		// pieces would lose onGround after the first upward piece, could not step any more and fall short,
		// and the server would reject the move ("moved wrongly") and snap the boat back.
		if (this.iceslabs$subMoving || this.noClip
				|| moverType != MovementType.SELF
				// cobwebs and the like scale the whole move once; leave that to vanilla
				|| this.movementMultiplier.lengthSquared() > 1.0E-7) {
			return;
		}

		double length = delta.horizontalLength();
		if (length <= ICESLABS_MAX_SUB_MOVE || !iceslabs$hasIceSlabStep(boat, delta)) {
			return;
		}

		int pieces = MathHelper.ceil(length / ICESLABS_MAX_SUB_MOVE);
		Vec3d piece = delta.multiply(1.0 / pieces);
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

		// getVelocityMultiplier() returned 1 for the pieces; apply the real factor once, like a single vanilla move()
		float speedFactor = this.getVelocityMultiplier();
		this.setVelocity(this.getVelocity().multiply(speedFactor, 1.0, speedFactor));
		ci.cancel();
	}

	@Inject(method = "move", at = @At("RETURN"))
	private void iceslabs$afterMove(MovementType moverType, Vec3d delta, CallbackInfo ci) {
		this.iceslabs$movement = null;
	}

	@Inject(method = "getVelocityMultiplier", at = @At("HEAD"), cancellable = true)
	private void iceslabs$noSpeedFactorPerPiece(CallbackInfoReturnable<Float> cir) {
		if (this.iceslabs$subMoving) {
			cir.setReturnValue(1.0f);
		}
	}

	@Inject(method = "getStepHeight", at = @At("HEAD"), cancellable = true)
	private void iceslabs$climbIceSlabs(CallbackInfoReturnable<Float> cir) {
		if (!((Object) this instanceof AbstractBoatEntity boat)) {
			return;
		}
		Vec3d motion = this.iceslabs$movement != null ? this.iceslabs$movement : boat.getVelocity();
		if (iceslabs$hasIceSlabStep(boat, motion)) {
			cir.setReturnValue(ICESLABS_STEP_HEIGHT);
		}
	}

	/** True if an ice slab whose top is a climbable step above the boat's bottom lies in the area swept by motion. */
	@Unique
	private static boolean iceslabs$hasIceSlabStep(AbstractBoatEntity boat, Vec3d motion) {
		if (motion.horizontalLengthSquared() < 1.0E-6) {
			return false;
		}

		Box box = boat.getBoundingBox();
		Box swept = box.stretch(motion.x, 0.0, motion.z).expand(0.05, 0.0, 0.05);
		double bottom = box.minY;

		int minX = MathHelper.floor(swept.minX);
		int maxX = MathHelper.floor(swept.maxX);
		int minZ = MathHelper.floor(swept.minZ);
		int maxZ = MathHelper.floor(swept.maxZ);
		int minY = MathHelper.floor(bottom + 1.0E-3);
		int maxY = MathHelper.floor(bottom + ICESLABS_STEP_HEIGHT);

		World world = boat.getEntityWorld();
		BlockPos.Mutable pos = new BlockPos.Mutable();

		for (int y = minY; y <= maxY; y++) {
			for (int x = minX; x <= maxX; x++) {
				for (int z = minZ; z <= maxZ; z++) {
					BlockState state = world.getBlockState(pos.set(x, y, z));
					if (!ModBlocks.isIceSlab(state)) {
						continue;
					}
					double top = y + (state.get(SlabBlock.TYPE) == SlabType.BOTTOM ? 0.5 : 1.0);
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
