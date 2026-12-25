package io.github.duzzl.flashbackmcp.integration.mixin;

import io.github.duzzl.flashbackmcp.integration.PlaybackTextLimit;
import java.util.function.BiConsumer;
import net.minecraft.client.StringSplitter;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Playback text limit for line wrapping: while a replay opened by Flashback MCP plays, a text with too many characters
 * or line breaks is wrapped as a short placeholder. Every component wrap (chat, tab list, text displays, tooltips) ends
 * here. See {@link PlaybackTextLimit#wrapAllowed}.
 */
@Mixin(StringSplitter.class)
public abstract class StringSplitterMixin {
	@Inject(method = "splitLines(Lnet/minecraft/network/chat/FormattedText;ILnet/minecraft/network/chat/Style;Ljava/util/function/BiConsumer;)V",
			at = @At("HEAD"), cancellable = true)
	private void flashbackmcp$limitWrap(FormattedText text, int maxWidth, Style style, BiConsumer<FormattedText, Boolean> output,
										CallbackInfo ci) {
		if (PlaybackTextLimit.active() && !PlaybackTextLimit.wrapAllowed(text)) {
			output.accept(FormattedText.of(PlaybackTextLimit.placeholder(), style), Boolean.FALSE);
			ci.cancel();
		}
	}
}
