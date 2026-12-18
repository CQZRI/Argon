package net.vulkanmod.config.gui;

import com.mojang.blaze3d.systems.DeviceInfo;
import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Options;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.CycleButton;
import net.minecraft.client.gui.components.StringWidget;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.layouts.LinearLayout;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.options.OptionsSubScreen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.vulkanmod.Initializer;
import net.vulkanmod.config.Config;
import net.vulkanmod.vklibrary.VkLibraryFrameStats;
import net.vulkanmod.vulkan.Renderer;

import java.io.IOException;

public final class VkLibrarySettingsScreen extends OptionsSubScreen {
    private final Config config;
    private CycleButton<Integer> queue;
    private CycleButton<Boolean> animations;
    private CycleButton<Boolean> entities;
    private CycleButton<Boolean> faces;
    private CycleButton<Boolean> statistics;
    private Button apply;

    public VkLibrarySettingsScreen(Screen parent, Options options, Config config) {
        super(parent, options, Component.literal("VkLibrary"));
        this.config = config;
    }

    private static Component label(String key) {
        return Component.translatable("vklibrary.settings." + key);
    }

    @Override
    protected void addOptions() {
        // Preserve edits if a GUI-scale change causes the screen to be rebuilt.
        Config.Graphics current = queue == null ? config.graphics() : selection();
        boolean logging = statistics == null ? VkLibraryFrameStats.isEnabled() : current.frameStats();
        DeviceInfo device = RenderSystem.getDevice().getDeviceInfo();
        list.addBig(new StringWidget(310, 20, Component.literal(device.name()).withStyle(ChatFormatting.AQUA), font)
                .setMaxWidth(310));

        list.addHeader(label("render"));
        queue = CycleButton.<Integer>builder(value -> Component.literal(value.toString()), current.queueSize())
                .withValues(2, 3, 4, 5)
                .withTooltip(value -> Tooltip.create(label("queue.tip")))
                .create(label("queue"), (button, value) -> clearError());
        animations = toggle("animations", current.textureAnimations());
        entities = toggle("entities", current.entityCulling());
        faces = toggle("faces", current.backFaceCulling());
        list.addSmall(queue, animations);
        list.addSmall(entities, faces);

        list.addHeader(label("diagnostics"));
        boolean dynamic = device.underlyingExtensions().contains("VK_KHR_dynamic_rendering");
        boolean push = device.underlyingExtensions().contains("VK_KHR_push_descriptor");
        Component path = Component.translatable("vklibrary.settings.path",
                label(dynamic ? "dynamic" : "legacy"), label(push ? "push" : "sets"));
        list.addBig(new StringWidget(310, 20, path.copy().withStyle(ChatFormatting.GRAY), font).setMaxWidth(310));
        statistics = toggle("stats", logging);
        Button copy = Button.builder(label("copy"), button -> {
            String details = "VkLibrary " + Initializer.getVersion() + "\n" + device.name() + "\n"
                    + device.driverInfo() + "\n" + device.backendName() + " / " + path.getString();
            minecraft.keyboardHandler.setClipboard(details);
            button.setMessage(label("copied").copy().withStyle(ChatFormatting.GREEN));
        }).tooltip(Tooltip.create(label("copy.tip"))).build();
        list.addSmall(statistics, copy);
    }

    private CycleButton<Boolean> toggle(String key, boolean value) {
        return CycleButton.onOffBuilder(value).withTooltip(ignored -> Tooltip.create(label(key + ".tip")))
                .create(label(key), (button, selected) -> clearError());
    }

    private Config.Graphics selection() {
        return new Config.Graphics(queue.getValue(), animations.getValue(), entities.getValue(),
                faces.getValue(), statistics.getValue());
    }

    @Override
    protected void addFooter() {
        LinearLayout row = layout.addToFooter(LinearLayout.horizontal().spacing(5));
        row.addChild(Button.builder(label("reset"), button -> resetDefaults()).width(100).build());
        row.addChild(Button.builder(CommonComponents.GUI_CANCEL, button -> onClose()).width(100).build());
        apply = row.addChild(Button.builder(label("apply"), button -> save()).width(100).build());
    }

    private void resetDefaults() {
        Config.Graphics defaults = new Config().graphics();
        queue.setValue(defaults.queueSize());
        animations.setValue(defaults.textureAnimations());
        entities.setValue(defaults.entityCulling());
        faces.setValue(defaults.backFaceCulling());
        statistics.setValue(defaults.frameStats());
        clearError();
    }

    private void clearError() {
        if (apply == null) return;
        apply.setMessage(label("apply"));
        apply.setTooltip(null);
    }

    private void save() {
        Config.Graphics next = selection();
        boolean resize = next.queueSize() != config.frameQueueSize;
        try {
            config.saveGraphics(next);
        } catch (IOException error) {
            Initializer.LOGGER.error("Failed to save VkLibrary settings", error);
            apply.setMessage(label("retry").copy().withStyle(ChatFormatting.RED));
            apply.setTooltip(Tooltip.create(label("error")));
            return;
        }
        VkLibraryFrameStats.setEnabled(next.frameStats());
        if (resize && Renderer.getInstance() != null) Renderer.scheduleSwapChainUpdate();
        onClose();
    }

    @Override
    public void onClose() {
        minecraft.gui.setScreen(lastScreen);
    }
}
