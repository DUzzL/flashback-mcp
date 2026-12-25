package io.github.duzzl.flashbackmcp.integration.mixin.flashback;

import com.moulberry.flashback.editor.ui.windows.ExportDoneWindow;
import io.github.duzzl.flashbackmcp.integration.ExportDoneCleanup;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Suppresses Flashback's "Export Done" popup for exports and preview frames started by Flashback MCP and closes their
 * thumbnail image immediately so preview batches do not accumulate off-heap NativeImages or GPU textures.
 * Manual exports started in Flashback's UI are not tracked and pass through untouched. Optional: if Flashback changes
 * the method, the mixin is skipped and ExportBridge cleans up the entry on the client thread after each export finishes.
 */
@Mixin(value = ExportDoneWindow.class, remap = false)
abstract class ExportDoneWindowMixin {
	@Inject(method = "addFinishedExportEntry", at = @At("HEAD"), cancellable = true, require = 0)
	private static void flashbackmcp$skipMcpExportDone(ExportDoneWindow.FinishedExportEntry entry, CallbackInfo ci) {
		if (ExportDoneCleanup.interceptAdd(entry)) {
			ci.cancel();
		}
	}
}
