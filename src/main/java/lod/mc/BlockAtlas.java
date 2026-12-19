/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  com.mojang.blaze3d.platform.NativeImage
 *  net.minecraft.client.renderer.texture.TextureAtlasSprite
 */
package lod.mc;

import com.mojang.blaze3d.platform.NativeImage;
import java.util.IdentityHashMap;
import java.util.Map;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;

public final class BlockAtlas {
    public static final int SIZE = 1024;
    public static final int TILE = 16;
    public static final int TILES = 64;
    public static final int NO_TILE = 65535;
    private static final int[] PIXELS = new int[0x100000];
    private static final Map<TextureAtlasSprite, Integer> INDEX = new IdentityHashMap<TextureAtlasSprite, Integer>();
    private static int nextTile;

    private BlockAtlas() {
    }

    public static short indexOf(TextureAtlasSprite textureAtlasSprite) {
        if (textureAtlasSprite == null) {
            return -1;
        }
        Integer n = INDEX.get(textureAtlasSprite);
        if (n != null) {
            return (short)n.intValue();
        }
        if (nextTile >= 4096) {
            return -1;
        }
        int n2 = nextTile++;
        BlockAtlas.copy(textureAtlasSprite, n2);
        INDEX.put(textureAtlasSprite, n2);
        return (short)n2;
    }

    private static void copy(TextureAtlasSprite textureAtlasSprite, int n) {
        NativeImage nativeImage = textureAtlasSprite.contents().getOriginalImage();
        int n2 = nativeImage.getWidth();
        int n3 = nativeImage.getHeight();
        int[] nArray = nativeImage.getPixelsABGR();
        int n4 = n % 64 * 16;
        int n5 = n / 64 * 16;
        for (int i = 0; i < 16; ++i) {
            int n6 = i * n3 / 16;
            for (int j = 0; j < 16; ++j) {
                int n7 = j * n2 / 16;
                BlockAtlas.PIXELS[(n5 + i) * 1024 + n4 + j] = nArray[n6 * n2 + n7];
            }
        }
    }

    public static int[] pixels() {
        return PIXELS;
    }

    public static byte[] rgba() {
        byte[] byArray = new byte[0x400000];
        for (int i = 0; i < PIXELS.length; ++i) {
            int n = PIXELS[i];
            byArray[i * 4] = (byte)(n & 0xFF);
            byArray[i * 4 + 1] = (byte)(n >> 8 & 0xFF);
            byArray[i * 4 + 2] = (byte)(n >> 16 & 0xFF);
            byArray[i * 4 + 3] = (byte)(n >> 24 & 0xFF);
        }
        return byArray;
    }
}

