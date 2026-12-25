package io.github.duzzl.flashbackmcp.analysis.decode;

import io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter;
import io.github.duzzl.replaycore.analysis.ReplayAnalysis;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.network.chat.Style;
import net.minecraft.network.chat.numbers.FixedFormat;
import net.minecraft.network.syncher.EntityDataSerializers;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.Items;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.analyze;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.configuration;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.game;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.localPlayer;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.login;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.pov;
import static io.github.duzzl.flashbackmcp.analysis.decode.FlashbackPackets.systemChat;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.ACCURATE_PLAYER_POSITION;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CONFIGURATION_PACKET;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.CREATE_LOCAL_PLAYER;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.MOVE_ENTITIES;
import static io.github.duzzl.flashbackmcp.analysis.reader.FlashbackTestWriter.POV_CHANGES;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RecordingDecoderSecurityTest {
	@TempDir
	Path dir;

	@BeforeAll
	static void bootstrap() {
		McTestBootstrap.init();
	}

	@Test
	void untypedSeparatorChainIsRefusedBeforeVanillaDecode() {
		CompoundTag bomb = separatorChain(40, leafSelector("a"));
		byte[] packet = game("system_chat", buf -> {
			buf.writeNbt(bomb);
			buf.writeBoolean(false);
		});
		assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
			ReplayAnalysis analysis = analyze(replay(packet));
			assertEquals(Map.of("system_chat", 1), analysis.decodeErrors);
			assertEquals(1, analysis.unsafeTextPackets);
		});
	}

	@Test
	void shortSeparatorChainWithLargeStringSelectorIsRefusedBeforeVanillaDecode() {
		CompoundTag bomb = separatorChain(10, leafSelector("x".repeat(65_000)));
		byte[] packet = game("system_chat", buf -> {
			buf.writeNbt(bomb);
			buf.writeBoolean(false);
		});
		assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
			ReplayAnalysis analysis = analyze(replay(packet));
			assertEquals(Map.of("system_chat", 1), analysis.decodeErrors);
			assertEquals(1, analysis.unsafeTextPackets);
		});
	}

	@Test
	void decodeWorkRespectsCancellation() {
		CompoundTag tag = separatorChain(4, leafSelector("ok"));
		assertThrows(RecordingDecoder.DecodeCancelledException.class,
				() -> RecordingDecoder.decodeWork(tag, 100_000, () -> true));
	}

	@Test
	void ordinaryStyledComponentsStillDecode() throws Exception {
		Component styled = Component.translatable("chat.type.text",
				Component.literal("Steve"),
				Component.literal("hello").withStyle(Style.EMPTY.withBold(true)));
		ReplayAnalysis analysis = analyze(replay(systemChat(styled, false)));
		assertTrue(analysis.decodeErrors.isEmpty(), analysis.decodeErrors.toString());
		assertEquals(0, analysis.unsafeTextPackets);
		assertEquals(1, analysis.events.stream().filter(e -> "chat".equals(e.type)).count());
	}

	@Test
	void showDialogSeparatorBombIsRefusedWhileBenignPasses() throws Exception {
		CompoundTag bombDialog = new CompoundTag();
		bombDialog.putString("type", "minecraft:notice");
		bombDialog.put("title", separatorChain(40, leafSelector("a")));
		byte[] bad = configuration("show_dialog", buf -> buf.writeNbt(bombDialog));
		assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
			FlashbackTestWriter w = new FlashbackTestWriter();
			baseSegment(w).snapshot(CONFIGURATION_PACKET, bad).ticks(1);
			ReplayAnalysis a = analyze(w.write(dir.resolve("dialog_bad.zip")));
			assertEquals(1, a.unsafeTextPackets);
		});

		CompoundTag okDialog = new CompoundTag();
		okDialog.putString("type", "minecraft:notice");
		okDialog.putString("title", "Welcome");
		byte[] ok = configuration("show_dialog", buf -> buf.writeNbt(okDialog));
		FlashbackTestWriter okWriter = new FlashbackTestWriter();
		okWriter.segment()
				.snapshot(CONFIGURATION_PACKET, ok)
				.snapshotGame(login(1, "minecraft:overworld"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0))
				.ticks(1);
		ReplayAnalysis okAnalysis = analyze(okWriter.write(dir.resolve("dialog_ok.zip")));
		assertEquals(0, okAnalysis.unsafeTextPackets);
		assertEquals(0, okAnalysis.unplayableActions);

		byte[] trailing = configuration("show_dialog", buf -> {
			buf.writeNbt(okDialog);
			buf.writeByte(0x01);
		});
		FlashbackTestWriter trailWriter = new FlashbackTestWriter();
		trailWriter.segment()
				.snapshot(CONFIGURATION_PACKET, trailing)
				.snapshotGame(login(1, "minecraft:overworld"))
				.ticks(1);
		ReplayAnalysis trailAnalysis = analyze(trailWriter.write(dir.resolve("dialog_trail.zip")));
		assertEquals(1, trailAnalysis.unplayableActions);
	}

	@Test
	void entityDataUnknownSerializerItemStackAndFixedFormatAreChecked() throws Exception {
		CompoundTag sepBomb = separatorChain(40, leafSelector("a"));
		Component textBomb = textBomb();

		// Unknown serializer ID before a COMPONENT entry flags unsafeText.
		byte[] unknownSerializer = game("set_entity_data", buf -> {
			buf.writeVarInt(1);
			buf.writeByte(0);
			buf.writeVarInt(9999);
			buf.writeByte(2);
			buf.writeVarInt(EntityDataSerializers.getSerializedId(EntityDataSerializers.COMPONENT));
			ComponentSerialization.STREAM_CODEC.encode(buf, textBomb);
			buf.writeByte(0xFF);
		});
		assertEquals(1, analyze(replay(unknownSerializer)).unsafeTextPackets);

		// ITEM_STACK with CUSTOM_NAME separator chain flags unsafeText without hanging.
		byte[] itemBomb = game("set_entity_data", buf -> {
			buf.writeVarInt(1);
			buf.writeByte(8);
			buf.writeVarInt(EntityDataSerializers.getSerializedId(EntityDataSerializers.ITEM_STACK));
			buf.writeVarInt(1); // count
			Item.STREAM_CODEC.encode(buf, Items.STONE.builtInRegistryHolder());
			buf.writeVarInt(1); // added components
			buf.writeVarInt(0); // removed components
			DataComponentType.STREAM_CODEC.encode(buf, DataComponents.CUSTOM_NAME);
			buf.writeNbt(sepBomb);
			buf.writeByte(0xFF);
		});
		assertTimeoutPreemptively(Duration.ofSeconds(5), () ->
				assertEquals(1, analyze(replay(itemBomb)).unsafeTextPackets));

		// ITEM_STACK with benign CUSTOM_NAME passes cleanly.
		byte[] itemOk = game("set_entity_data", buf -> {
			buf.writeVarInt(1);
			buf.writeByte(8);
			buf.writeVarInt(EntityDataSerializers.getSerializedId(EntityDataSerializers.ITEM_STACK));
			buf.writeVarInt(1);
			Item.STREAM_CODEC.encode(buf, Items.STONE.builtInRegistryHolder());
			buf.writeVarInt(1);
			buf.writeVarInt(0);
			DataComponentType.STREAM_CODEC.encode(buf, DataComponents.CUSTOM_NAME);
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("Cobble"));
			buf.writeByte(0xFF);
		});
		ReplayAnalysis okItemAnalysis = analyze(replay(itemOk));
		assertEquals(0, okItemAnalysis.unsafeTextPackets);
		assertEquals(0, okItemAnalysis.unplayableActions);

		// Dynamic-registry CAT_VARIANT keeps alignment so a following OPTIONAL_COMPONENT bomb is still caught.
		byte[] afterVariant = game("set_entity_data", buf -> {
			buf.writeVarInt(1);
			buf.writeByte(19);
			buf.writeVarInt(EntityDataSerializers.getSerializedId(EntityDataSerializers.CAT_VARIANT));
			buf.writeVarInt(0);
			buf.writeByte(2);
			buf.writeVarInt(EntityDataSerializers.getSerializedId(EntityDataSerializers.OPTIONAL_COMPONENT));
			buf.writeBoolean(true);
			ComponentSerialization.STREAM_CODEC.encode(buf, textBomb);
			buf.writeByte(0xFF);
		});
		assertEquals(1, analyze(replay(afterVariant)).unsafeTextPackets);

		// set_objective with FixedFormat bomb is caught.
		int fixedId = BuiltInRegistries.NUMBER_FORMAT_TYPE.getId(FixedFormat.TYPE);
		byte[] objFixed = game("set_objective", buf -> {
			buf.writeUtf("obj");
			buf.writeByte(0);
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("Score"));
			buf.writeEnum(ObjectiveCriteria.RenderType.INTEGER);
			buf.writeBoolean(true);
			buf.writeVarInt(fixedId);
			ComponentSerialization.STREAM_CODEC.encode(buf, textBomb);
		});
		assertEquals(1, analyze(replay(objFixed)).unsafeTextPackets);

		// set_score with FixedFormat bomb is caught.
		byte[] scoreFixed = game("set_score", buf -> {
			buf.writeUtf("Steve");
			buf.writeUtf("obj");
			buf.writeVarInt(1);
			buf.writeBoolean(false);
			buf.writeBoolean(true);
			buf.writeVarInt(fixedId);
			ComponentSerialization.STREAM_CODEC.encode(buf, textBomb);
		});
		assertEquals(1, analyze(replay(scoreFixed)).unsafeTextPackets);
	}

	@Test
	void malformedOrTrailingFlashbackActionsAreUnplayableIncludingCheckOnly() throws Exception {
		byte[] localWithTrailing = FlashbackPackets.payload(buf -> {
			buf.writeBytes(localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0));
			buf.writeByte(0x7F);
		});
		byte[] moveTrailing = FlashbackPackets.payload(buf -> {
			buf.writeVarInt(0);
			buf.writeByte(0x01);
		});
		byte[] accTrailing = FlashbackPackets.payload(buf -> {
			buf.writeVarInt(1);
			buf.writeVarInt(0);
			buf.writeByte(0x02);
		});

		for (Map.Entry<String, byte[]> entry : Map.of(
				CREATE_LOCAL_PLAYER, localWithTrailing,
				MOVE_ENTITIES, moveTrailing,
				ACCURATE_PLAYER_POSITION, accTrailing).entrySet()) {
			// Played segment (c0.flashback).
			FlashbackTestWriter played = new FlashbackTestWriter();
			baseSegment(played).ticks(1).action(entry.getKey(), entry.getValue()).ticks(1);
			assertTrue(analyze(played.write(dir.resolve("act_" + System.nanoTime() + ".zip"))).unplayableActions > 0, entry.getKey());

			// Check-only snapshot in subsequent segment (c1.flashback).
			FlashbackTestWriter checkOnly = new FlashbackTestWriter();
			baseSegment(checkOnly).ticks(1);
			checkOnly.segment().snapshot(entry.getKey(), entry.getValue()).ticks(1);
			assertTrue(analyze(checkOnly.write(dir.resolve("act_co_" + System.nanoTime() + ".zip"))).unplayableActions > 0,
					"checkOnly " + entry.getKey());
		}

		// pov_changes_optional with truncated VarInt at packet #0 still flags unplayable AND checks packet #1.
		byte[] badPacket0 = new byte[]{(byte) 0xFF};
		byte[] bombChat = systemChat(textBomb(), false);
		FlashbackTestWriter povWriter = new FlashbackTestWriter();
		baseSegment(povWriter).ticks(1).action(POV_CHANGES, pov(UUID.randomUUID(), badPacket0, bombChat)).ticks(1);
		ReplayAnalysis povAnalysis = analyze(povWriter.write(dir.resolve("pov_cont.zip")));
		assertTrue(povAnalysis.unplayableActions > 0);
		assertEquals(1, povAnalysis.unsafeTextPackets);
	}

	@Test
	void negativePovContainerIdsAndTrailingGameBytesAreUnplayable() throws Exception {
		byte[] negData = game("container_set_data", buf -> {
			buf.writeContainerId(1);
			buf.writeShort(-1);
			buf.writeShort(0);
		});
		FlashbackTestWriter negDataWriter = new FlashbackTestWriter();
		baseSegment(negDataWriter).ticks(1).action(POV_CHANGES, pov(UUID.randomUUID(), negData)).ticks(1);
		assertTrue(analyze(negDataWriter.write(dir.resolve("neg_data.zip"))).unplayableActions > 0);

		byte[] negSlot = game("container_set_slot", buf -> {
			buf.writeContainerId(1);
			buf.writeVarInt(0);
			buf.writeShort(-1);
			buf.writeVarInt(0); // empty ItemStack
		});
		FlashbackTestWriter negSlotWriter = new FlashbackTestWriter();
		baseSegment(negSlotWriter).ticks(1).action(POV_CHANGES, pov(UUID.randomUUID(), negSlot)).ticks(1);
		assertTrue(analyze(negSlotWriter.write(dir.resolve("neg_slot.zip"))).unplayableActions > 0);

		byte[] trailingGame = game("system_chat", buf -> {
			ComponentSerialization.STREAM_CODEC.encode(buf, Component.literal("hi"));
			buf.writeBoolean(false);
			buf.writeByte(0x55);
		});
		assertTrue(analyze(replay(trailingGame)).unplayableActions > 0);
	}

	private static FlashbackTestWriter.Segment baseSegment(FlashbackTestWriter writer) {
		return writer.segment()
				.snapshotGame(login(1, "minecraft:overworld"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0));
	}

	private static Component textBomb() {
		Component c = Component.translatable("");
		for (int i = 0; i < 40; i++) {
			c = Component.translatable("%1$s%1$s", c);
		}
		return c;
	}

	private Path replay(byte[] packet) throws Exception {
		FlashbackTestWriter writer = new FlashbackTestWriter();
		writer.segment()
				.snapshotGame(login(1, "minecraft:overworld"))
				.snapshot(CREATE_LOCAL_PLAYER, localPlayer(UUID.randomUUID(), "Steve", 0, 64, 0))
				.ticks(1).game(packet).ticks(1);
		return writer.write(dir.resolve("r" + System.nanoTime() + ".zip"));
	}

	private static CompoundTag separatorChain(int depth, CompoundTag leaf) {
		CompoundTag current = leaf;
		for (int i = 0; i < depth; i++) {
			CompoundTag parent = new CompoundTag();
			parent.putString("selector", "@a");
			parent.put("separator", current);
			current = parent;
		}
		return current;
	}

	private static CompoundTag leafSelector(String value) {
		CompoundTag leaf = new CompoundTag();
		leaf.putString("selector", value);
		return leaf;
	}
}
