package io.github.duzzl.flashbackmcp.integration.mixin;

import io.github.duzzl.flashbackmcp.integration.PlaybackTextLimit;
import java.util.Optional;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.FormattedText;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.contents.TranslatableContents;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Playback text limit: while a replay opened by Flashback MCP plays, a translation that would expand too far, or that
 * would exceed the thread's current work window, is rendered as a short placeholder instead of being visited part by
 * part. On Minecraft 26.4 {@code TranslatableContents} only declares {@code visitUnbounded} overloads, which all
 * {@code FormattedText.visit}, {@code visitWithoutResult} and {@code Component.getString} calls delegate to. See
 * {@link PlaybackTextLimit}.
 */
@Mixin(TranslatableContents.class)
public abstract class TranslatableContentsMixin {
	/** Cost with the language it was computed for; one immutable value, so other threads never see half of it. */
	@Unique
	private PlaybackTextLimit.Cost flashbackmcp$cost;

	@Unique
	private boolean flashbackmcp$tooLarge() {
		if (!PlaybackTextLimit.active()) {
			return false;
		}
		Language language = Language.getInstance();
		PlaybackTextLimit.Cost cost = flashbackmcp$cost;
		if (cost == null || cost.language() != language) {
			cost = PlaybackTextLimit.cost((TranslatableContents) (Object) this, language);
			flashbackmcp$cost = cost;
		}
		return !PlaybackTextLimit.allow(cost.cost());
	}

	@Inject(method = "visitUnbounded(Lnet/minecraft/network/chat/FormattedText$ContentConsumer;)Ljava/util/Optional;",
			at = @At("HEAD"), cancellable = true)
	private <T> void flashbackmcp$limitPlain(FormattedText.ContentConsumer<T> output, CallbackInfoReturnable<Optional<T>> cir) {
		if (flashbackmcp$tooLarge()) {
			cir.setReturnValue(output.accept(PlaybackTextLimit.placeholder()));
		}
	}

	@Inject(method = "visitUnbounded(Lnet/minecraft/network/chat/FormattedText$StyledContentConsumer;Lnet/minecraft/network/chat/Style;)Ljava/util/Optional;",
			at = @At("HEAD"), cancellable = true)
	private <T> void flashbackmcp$limitStyled(FormattedText.StyledContentConsumer<T> output, Style style,
											  CallbackInfoReturnable<Optional<T>> cir) {
		if (flashbackmcp$tooLarge()) {
			cir.setReturnValue(output.accept(style, PlaybackTextLimit.placeholder()));
		}
	}
}
