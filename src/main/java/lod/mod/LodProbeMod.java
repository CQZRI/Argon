/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  com.mojang.brigadier.builder.LiteralArgumentBuilder
 *  net.minecraft.client.Minecraft
 *  net.minecraft.client.gui.screens.Screen
 *  net.minecraft.commands.Commands
 *  net.minecraft.world.entity.Entity
 *  net.minecraft.world.entity.Mob
 *  net.neoforged.bus.api.SubscribeEvent
 *  net.neoforged.fml.common.Mod
 *  net.neoforged.neoforge.client.event.RegisterClientCommandsEvent
 *  net.neoforged.neoforge.common.NeoForge
 *  net.neoforged.neoforge.event.entity.EntityJoinLevelEvent
 */
package lod.mod;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicBoolean;
import lod.core.Config;
import lod.mc.AiGoals;
import lod.mc.McLodProbe;
import lod.mc.NativeAccel;
import lod.mc.RustFramePipeline;
import lod.mc.RustLogic;
import lod.mod.AccelScreen;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.commands.Commands;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;

public final class LodProbeMod {
    private static final int MAX_LEVEL = 4;
    private static final double[] SPLIT_FRACTIONS = new double[]{0.0, 0.032, 0.107, 0.341, 0.683};
    private static final AtomicBoolean DONE = new AtomicBoolean();
    private static final Path GAME_DIR = Path.of(System.getProperty("user.dir", "."), new String[0]);

    public LodProbeMod() {
        NativeAccel.initialise(GAME_DIR);
        NeoForge.EVENT_BUS.register(LodProbeMod.class);
        if ("0".equals(System.getProperty("lodprobe.enabled", "1"))) {
            System.out.println("[lod] probe disabled by -Dlodprobe.enabled=0");
            return;
        }
        Thread thread = new Thread(LodProbeMod::poll, "lod-probe");
        thread.setDaemon(true);
        thread.start();
    }

    @SubscribeEvent
    public static void onEntityJoin(EntityJoinLevelEvent entityJoinLevelEvent) {
        Entity entity = entityJoinLevelEvent.getEntity();
        if (entity instanceof Mob) {
            Mob mob = (Mob)entity;
            try {
                AiGoals.apply(mob);
            }
            catch (Throwable throwable) {
                System.out.println("[lod] ai strip failed: " + String.valueOf(throwable));
            }
        }
    }

    @SubscribeEvent
    public static void onCommands(RegisterClientCommandsEvent registerClientCommandsEvent) {
        registerClientCommandsEvent.getDispatcher().register((LiteralArgumentBuilder)Commands.literal((String)"lodaccel").executes(commandContext -> {
            Minecraft minecraft = Minecraft.getInstance();
            minecraft.execute(() -> minecraft.setScreenAndShow((Screen)new AccelScreen(GAME_DIR)));
            return 1;
        }));
    }

    private static void poll() {
        double d = Double.parseDouble(System.getProperty("lodprobe.radius", "1500"));
        double[] dArray = new double[SPLIT_FRACTIONS.length];
        for (int i = 0; i < dArray.length; ++i) {
            dArray[i] = SPLIT_FRACTIONS[i] * d;
        }
        Config config = new Config(32, 4, dArray, d);
        System.out.printf("[lod] probe armed: radius=%.0f splits=%.0f/%.0f/%.0f/%.0f%n", d, dArray[1], dArray[2], dArray[3], dArray[4]);
        for (int i = 1; i <= 600; ++i) {
            try {
                Thread.sleep(2000L);
            }
            catch (InterruptedException interruptedException) {
                Thread.currentThread().interrupt();
                return;
            }
            Minecraft minecraft = Minecraft.getInstance();
            if (minecraft == null || minecraft.level == null || minecraft.player == null) continue;
            if (!DONE.compareAndSet(false, true)) {
                return;
            }
            if (NativeAccel.enabled() && !lod.mc.VrHost.enabled()) {
                try {
                    RustFramePipeline.start(minecraft.level);
                }
                catch (Throwable throwable) {
                    System.out.println("[lod] rust frame pipeline failed: " + String.valueOf(throwable));
                }
                try {
                    RustLogic.selfTest();
                }
                catch (Throwable throwable) {
                    System.out.println("[lod] rust logic self test failed: " + String.valueOf(throwable));
                }
            }
            try {
                McLodProbe.run(config);
            }
            catch (Throwable throwable) {
                System.out.println("[lod] probe failed: " + String.valueOf(throwable));
                throwable.printStackTrace();
            }
            return;
        }
        System.out.println("[lod] probe gave up waiting for a world");
    }
}

