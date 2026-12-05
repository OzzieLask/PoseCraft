package com.posecraft.client;

import com.posecraft.client.PoseCraftConfig.PerformMode;
import com.posecraft.client.PoseCraftConfig.PreviewStyle;
import com.posecraft.client.capture.WebcamCapture;
import com.posecraft.client.net.RelayClient;
import java.util.Objects;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.DoubleConsumer;
import java.util.function.DoubleFunction;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.AbstractSliderButton;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.Component;

/**
 * PoseCraft settings, styled like the vanilla options screens. Opened from Mod Menu, the
 * {@code /posecraft} command, or its key binding (unbound by default). Changes apply immediately
 * and are saved when the screen closes.
 */
public final class PoseCraftSettingsScreen extends OptionsSubScreen {
	/** Relay settings when the screen opened: the connection restarts on close if they changed. */
	private final String relayAtOpen = PoseCraftConfig.get().relayAddress;
	private final boolean shareAtOpen = PoseCraftConfig.get().sharePoses;

	public PoseCraftSettingsScreen(Screen parent) {
		super(parent, Minecraft.getInstance().options, Component.translatable("posecraft.settings.title"));
	}

	@Override
	protected void addOptions() {
		PoseCraftConfig c = PoseCraftConfig.get();

		// ---- Camera
		list.addHeader(Component.translatable("posecraft.settings.section.camera"));
		List<String> cameras = new ArrayList<>();
		if (WebcamCapture.initSubsystem()) {
			for (WebcamCapture.CameraInfo info : WebcamCapture.listCameras()) cameras.add(info.name());
		}
		if (cameras.isEmpty()) {
			Button none = Button.builder(Component.translatable("posecraft.settings.camera.none"), b -> {}).build();
			none.active = false;
			list.addBig(none);
		} else {
			String current = c.camera != null && cameras.contains(c.camera) ? c.camera : cameras.getFirst();
			list.addBig(CycleButton.builder((String name) -> Component.literal(name), current)
					.withValues(cameras)
					.withTooltip(v -> Tooltip.create(Component.translatable("posecraft.settings.camera.tooltip")))
					.create(Component.translatable("posecraft.settings.camera"), (b, name) -> {
						c.camera = name;
						MocapController.restartCamera();
					}));
		}
		list.addSmall(
				CycleButton.builder((PreviewMode m) -> Component.translatable("posecraft.settings.preview." + m.name().toLowerCase(Locale.ROOT)),
								!MocapState.isPreviewEnabled() ? PreviewMode.OFF
										: c.previewStyle == PreviewStyle.SKELETON ? PreviewMode.SKELETON : PreviewMode.CAMERA)
						.withValues(PreviewMode.values())
						.withTooltip(v -> Tooltip.create(Component.translatable("posecraft.settings.preview.tooltip")))
						.create(Component.translatable("posecraft.settings.preview"), (b, m) -> {
							if (m != PreviewMode.OFF) c.previewStyle = m == PreviewMode.SKELETON ? PreviewStyle.SKELETON : PreviewStyle.CAMERA;
							MocapState.setPreviewEnabled(m != PreviewMode.OFF);
						}),
				CycleButton.onOffBuilder(c.framingHints)
						.withTooltip(v -> Tooltip.create(Component.translatable("posecraft.settings.hints.tooltip")))
						.create(Component.translatable("posecraft.settings.hints"), (b, on) -> c.framingHints = on));

		// ---- Motion
		list.addHeader(Component.translatable("posecraft.settings.section.motion"));
		list.addSmall(
				new Slider(Component.translatable("posecraft.settings.smoothness"), c.smoothness,
						v -> Component.translatable(v < 0.2 ? "posecraft.settings.smoothness.snappy"
								: v > 0.8 ? "posecraft.settings.smoothness.floaty" : "posecraft.settings.smoothness.balanced"),
						v -> c.smoothness = (float) v,
						Component.translatable("posecraft.settings.smoothness.tooltip")),
				new Slider(Component.translatable("posecraft.settings.exaggeration"), c.exaggeration / 2.0,
						v -> Component.literal(String.format(Locale.ROOT, "%.0f%%", v * 200)),
						v -> c.exaggeration = (float) (v * 2.0),
						Component.translatable("posecraft.settings.exaggeration.tooltip")));
		list.addSmall(
				CycleButton.builder((PerformMode m) -> Component.translatable("posecraft.settings.perform." + m.name().toLowerCase(Locale.ROOT)), c.performMode)
						.withValues(PerformMode.values())
						.withTooltip(v -> Tooltip.create(Component.translatable("posecraft.settings.perform.tooltip")))
						.create(Component.translatable("posecraft.settings.perform"), (b, m) -> {
							c.performMode = m;
							MocapState.setPerforming(false);
						}),
				CycleButton.onOffBuilder(c.mirror)
						.withTooltip(v -> Tooltip.create(Component.translatable("posecraft.settings.mirror.tooltip")))
						.create(Component.translatable("posecraft.settings.mirror"), (b, on) -> c.mirror = on));

		// ---- Multiplayer
		list.addHeader(Component.translatable("posecraft.settings.section.multiplayer"));
		StringWidget status = new StringWidget(Button.DEFAULT_WIDTH, Button.DEFAULT_HEIGHT, relayStatus(c), font);
		status.setMaxWidth(Button.DEFAULT_WIDTH);
		status.setTooltip(Tooltip.create(relayStatusTooltip(c)));
		list.addSmall(
				CycleButton.onOffBuilder(c.sharePoses)
						.withTooltip(v -> Tooltip.create(Component.translatable("posecraft.settings.share.tooltip")))
						.create(Component.translatable("posecraft.settings.share"), (b, on) -> c.sharePoses = on),
				status);
		EditBox relay = new EditBox(font, 0, 0, 310, Button.DEFAULT_HEIGHT, Component.translatable("posecraft.settings.relay"));
		relay.setMaxLength(200);
		relay.setValue(c.relayAddress == null ? "" : c.relayAddress);
		relay.setHint(Component.translatable("posecraft.settings.relay.hint").withStyle(ChatFormatting.DARK_GRAY));
		relay.setTooltip(Tooltip.create(Component.translatable("posecraft.settings.relay.tooltip")));
		relay.setResponder(v -> c.relayAddress = v.isBlank() ? null : v.trim());
		list.addBig(relay);

		// ---- Calibration
		list.addHeader(Component.translatable("posecraft.settings.section.calibration"));
		list.addBig(Button.builder(Component.translatable("posecraft.settings.recalibrate"), b -> {
			onClose();
			MocapController.recalibrate();
		}).tooltip(Tooltip.create(Component.translatable("posecraft.settings.recalibrate.tooltip"))).build());
	}

	@Override
	public void removed() {
		super.removed();
		PoseCraftConfig c = PoseCraftConfig.get();
		c.save();
		if (!Objects.equals(c.relayAddress, relayAtOpen) || c.sharePoses != shareAtOpen) RelayClient.reconnect();
	}

	private static Component relayStatus(PoseCraftConfig c) {
		return switch (RelayClient.status()) {
			case CONNECTED -> Component.translatable("posecraft.settings.relay.status.connected", RelayClient.onlineCount())
					.withStyle(ChatFormatting.GREEN);
			case CONNECTING -> Component.translatable("posecraft.settings.relay.status.connecting");
			case OFFLINE -> Component.translatable(c.usesDefaultRelay()
					? "posecraft.settings.relay.status.offline_demo" : "posecraft.settings.relay.status.offline")
					.withStyle(ChatFormatting.YELLOW);
			case REJECTED -> Component.translatable("posecraft.settings.relay.status.rejected").withStyle(ChatFormatting.RED);
			case OFF -> Component.translatable("posecraft.settings.relay.status.off").withStyle(ChatFormatting.GRAY);
		};
	}

	private static Component relayStatusTooltip(PoseCraftConfig c) {
		return switch (RelayClient.status()) {
			case OFFLINE -> Component.translatable(c.usesDefaultRelay()
					? "posecraft.relay.offline.demo" : "posecraft.settings.relay.status.offline.tooltip");
			case REJECTED -> Component.translatable("posecraft.relay.error." + Objects.requireNonNullElse(RelayClient.rejectReason(), "other"));
			case OFF -> Component.translatable("posecraft.settings.relay.status.off.tooltip");
			default -> Component.translatable("posecraft.settings.relay.status.tooltip");
		};
	}

	/** The preview button's choices: off, or on in one of the two styles. */
	private enum PreviewMode { OFF, CAMERA, SKELETON }

	/** A 0..1 slider showing "Label: value". */
	private static final class Slider extends AbstractSliderButton {
		private final Component label;
		private final DoubleFunction<Component> format;
		private final DoubleConsumer apply;

		Slider(Component label, double value, DoubleFunction<Component> format, DoubleConsumer apply, Component tooltip) {
			super(0, 0, Button.DEFAULT_WIDTH, Button.DEFAULT_HEIGHT, Component.empty(), Math.max(0, Math.min(1, value)));
			this.label = label;
			this.format = format;
			this.apply = apply;
			setTooltip(Tooltip.create(tooltip));
			updateMessage();
		}

		@Override
		protected void updateMessage() {
			setMessage(Component.translatable("options.generic_value", label, format.apply(value)));
		}

		@Override
		protected void applyValue() {
			apply.accept(value);
		}
	}
}
