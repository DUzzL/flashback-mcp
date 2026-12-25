package io.github.duzzl.flashbackmcp.integration.mixin.flashback;

import com.mojang.blaze3d.pipeline.RenderTarget;
import com.moulberry.flashback.exporting.ExportJob;
import io.github.duzzl.flashbackmcp.integration.ExportBridge;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lets Flashback MCP stop an export it started. Flashback's only cancel path is holding Escape; its per-frame check
 * returns true to stop, and this forces that result once a cancel was requested. Optional: if Flashback changes the
 * method, the mixin is skipped and exports can only be stopped in the game.
 */
@Mixin(value = ExportJob.class, remap = false)
abstract class ExportJobCancelMixin {
	@Inject(method = "finishFrameNormal", at = @At("RETURN"), cancellable = true, require = 0)
	private void flashbackmcp$cancel(RenderTarget target, int width, int height, CallbackInfoReturnable<Boolean> cir) {
		if (ExportBridge.cancelRequested((ExportJob) (Object) this)) {
			cir.setReturnValue(true);
		}
	}
}
