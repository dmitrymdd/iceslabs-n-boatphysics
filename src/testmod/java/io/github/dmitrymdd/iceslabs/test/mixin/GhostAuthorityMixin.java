package io.github.dmitrymdd.iceslabs.test.mixin;

import io.github.dmitrymdd.iceslabs.test.ReplayTest;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** A ghost boat behaves like a boat driven by a client: the server is not authoritative for it. */
@Mixin(Entity.class)
public abstract class GhostAuthorityMixin {

	@Inject(method = "isClientAuthoritative", at = @At("HEAD"), cancellable = true)
	private void iceslabsTest$ghostIsClientDriven(CallbackInfoReturnable<Boolean> cir) {
		if (ReplayTest.GHOSTS.contains(this)) {
			cir.setReturnValue(true);
		}
	}
}
