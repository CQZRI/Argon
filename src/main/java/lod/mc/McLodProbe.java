/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.minecraft.client.Minecraft
 *  net.minecraft.client.multiplayer.ClientLevel
 *  net.minecraft.client.player.LocalPlayer
 */
package lod.mc;

import java.util.List;
import lod.core.Config;
import lod.core.HeightmapMesher;
import lod.core.LodQuadTree;
import lod.core.LodSection;
import lod.mc.McTerrainSource;
import lod.mc.NativeAccel;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;

public final class McLodProbe {
    private McLodProbe() {
    }

    public static void run(Config config) {
        ClientLevel clientLevel = Minecraft.getInstance().level;
        if (clientLevel == null) {
            System.out.println("[lod] no level loaded, probe skipped");
            return;
        }
        McTerrainSource mcTerrainSource = new McTerrainSource(clientLevel);
        LodQuadTree lodQuadTree = new LodQuadTree(config, mcTerrainSource);
        LocalPlayer localPlayer = Minecraft.getInstance().player;
        double d = localPlayer != null ? localPlayer.getX() : 0.0;
        double d2 = localPlayer != null ? localPlayer.getZ() : 0.0;
        long l = System.nanoTime();
        List<LodSection> list = lodQuadTree.select(d, d2);
        long l2 = System.nanoTime() - l;
        int n = 0;
        for (LodSection lodSection : list) {
            int n2;
            int n3 = config.nodeSize(lodSection.key.level());
            int n4 = (int)(lodSection.key.originX() + (long)(n3 / 2));
            if (!mcTerrainSource.isLoaded(n4, n2 = (int)(lodSection.key.originZ() + (long)(n3 / 2)))) continue;
            ++n;
        }
        l = System.nanoTime();
        int n5 = 0;
        int n6 = 0;
        long l3 = 0L;
        for (LodSection lodSection : list) {
            HeightmapMesher.Mesh mesh = NativeAccel.mesh(lodSection, config);
            n5 += mesh.quadCount();
            n6 += mesh.vertexCount();
            l3 += (long)mesh.bytes();
        }
        long l4 = System.nanoTime() - l;
        System.out.printf("[lod] cam=(%.0f,%.0f) sections=%d loaded=%d cache=%d select=%.2fms mesh=%.2fms quads=%d verts=%d meshBytes=%dKiB sampleBytes=%dKiB%n", d, d2, list.size(), n, lodQuadTree.cachedSections(), (double)l2 / 1000000.0, (double)l4 / 1000000.0, n5, n6, l3 / 1024L, lodQuadTree.cachedBytes() / 1024L);
    }
}

