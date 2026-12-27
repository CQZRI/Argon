package lod.mc;

import com.mojang.blaze3d.vertex.VertexConsumer;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HashMap;
import lod.mixins.accessor.GameRendererAccessor;
import lod.mixins.accessor.GuiAccessor;
import lod.mixins.accessor.GuiRendererInvoker;
import net.minecraft.client.gui.render.GuiRenderer;
import net.vulkanmod.vklibrary.VkImageViewHandle;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.client.renderer.state.gui.GuiElementRenderState;
import net.minecraft.client.renderer.state.gui.GuiRenderState;

/**
 * GUI 图元捕获：把 MC 的 GuiRenderState 元素（矩形 / 贴图 / 文字字形）翻成中性顶点流（kind=6），
 * 交给 Rust 用 Vulkan 画（管线、纹理绑定、scissor、draw 全在 Rust）。
 *
 * <p>kind=6 payload：`[vertexCount u32][drawCount u32][顶点：pos2 uv2 rgba4 = 32B][绘制：first,count,slot,sx0,sy0,sx1,sy1 = 28B]`。
 */
public final class VrGui {
    private static final int MAX_VERTS = 65536;
    private static final int MAX_DRAWS = 1024;
    private static final int KIND_GUI = 6;

    private static final float[] SCRATCH = new float[MAX_VERTS * 8];
    private static final float[] OUT = new float[MAX_VERTS * 8];
    private static final int[] DRAWS = new int[MAX_DRAWS * 7];
    private static int scratchVerts;
    private static int outVerts;
    private static int drawCount;

    private static boolean failed;
    private static boolean extraPrepareFailed;
    private static final HashMap<Long, Integer> SLOT_BY_VIEW = new HashMap<>();
    private static final Capture CAPTURE = new Capture();

    private VrGui() {
    }

    /** 捕获是否可用（失败后原版 GuiRenderer.render 会恢复运行）。 */
    public static boolean active() {
        return !failed;
    }

    public static void capture(Minecraft minecraft) {
        if (failed) {
            return;
        }
        outVerts = 0;
        scratchVerts = 0;
        drawCount = 0;
        try {
            GuiRenderState state = ((GuiAccessor) minecraft.gui).vrgui$getGuiRenderState();
            if (state == null) {
                return;
            }
            GuiRenderer guiRenderer = ((GameRendererAccessor) minecraft.gameRenderer).vrgui$getGuiRenderer();
            if (guiRenderer != null) {
                if (!extraPrepareFailed) {
                    // 物品图标（GuiItemAtlas blit）与 PiP（实体预览/皮肤/书…）走原版离屏 →
                    // 产出 BlitRenderState，被下面 forEachElement 当普通图元抓走
                    try {
                        ((GuiRendererInvoker) guiRenderer).vrgui$preparePictureInPicture();
                        ((GuiRendererInvoker) guiRenderer).vrgui$prepareItemElements();
                    } catch (Throwable failure) {
                        extraPrepareFailed = true;
                        System.out.println("[vr] PiP/item prepare disabled: " + failure);
                    }
                }
                ((GuiRendererInvoker) guiRenderer).vrgui$prepareText();
            }
            VrHost.guiSize(minecraft.getWindow().getGuiScaledWidth(),
                    minecraft.getWindow().getGuiScaledHeight());
            state.forEachElement(element -> addElement(element), GuiRenderState.TraverseRange.ALL);
            writeRecord();
            // 原版 GuiRenderer.render 在 vr 模式下被跳过，这里负责清空本帧元素
            state.reset();
        } catch (Throwable failure) {
            failed = true;
            System.out.println("[vr] gui capture disabled: " + failure);
        }
    }

    private static void addElement(GuiElementRenderState element) {
        if (drawCount >= MAX_DRAWS) {
            return;
        }
        int startV = scratchVerts;
        CAPTURE.begin();
        element.buildVertices(CAPTURE);
        CAPTURE.finish();
        int n = scratchVerts - startV;
        if (n < 3) {
            scratchVerts = startV;
            return;
        }
        int firstOut = outVerts;
        if (n % 4 == 0) {
            for (int q = 0; q < n; q += 4) {
                int a = startV + q;
                emit(a);
                emit(a + 1);
                emit(a + 2);
                emit(a);
                emit(a + 2);
                emit(a + 3);
            }
        } else {
            for (int i = 0; i < n; i++) {
                emit(startV + i);
            }
        }
        scratchVerts = startV;
        int added = outVerts - firstOut;
        if (added <= 0) {
            return;
        }

        int slot = 0;
        try {
            var setup = element.textureSetup();
            var view = setup == null ? null : setup.texure0();
            if (view instanceof VkImageViewHandle handleView) {
                long handle = handleView.vkImageViewHandle();
                if (handle != 0L) {
                    Integer cached = SLOT_BY_VIEW.get(handle);
                    if (cached == null) {
                        cached = VrHost.guiTexture(handle);
                        SLOT_BY_VIEW.put(handle, cached);
                    }
                    slot = cached;
                }
            }
        } catch (Throwable ignored) {
        }

        int sx0 = -1;
        int sy0 = -1;
        int sx1 = -1;
        int sy1 = -1;
        ScreenRectangle scissor = element.scissorArea();
        if (scissor != null) {
            sx0 = scissor.left();
            sy0 = scissor.top();
            sx1 = scissor.right();
            sy1 = scissor.bottom();
            if (sx1 <= sx0 || sy1 <= sy0) {
                sx0 = -1;
                sy0 = -1;
                sx1 = -1;
                sy1 = -1;
            }
        }
        int p = drawCount * 7;
        DRAWS[p] = firstOut;
        DRAWS[p + 1] = added;
        DRAWS[p + 2] = slot;
        DRAWS[p + 3] = sx0;
        DRAWS[p + 4] = sy0;
        DRAWS[p + 5] = sx1;
        DRAWS[p + 6] = sy1;
        drawCount++;
    }

    private static void emit(int src) {
        if (outVerts >= MAX_VERTS) {
            return;
        }
        int s = src * 8;
        int d = outVerts * 8;
        System.arraycopy(SCRATCH, s, OUT, d, 8);
        outVerts++;
    }

    private static void writeRecord() {
        int vc = Math.min(outVerts, MAX_VERTS);
        int dc = Math.min(drawCount, MAX_DRAWS);
        int payload = 8 + vc * 32 + dc * 28;
        int record = 16 + payload;
        int offset = VrWorld.reserve(record);
        if (offset < 0) {
            return;
        }
        MemorySegment seg = VrWorld.ring().asSlice(offset, record);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 0, KIND_GUI);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 4, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 8, payload);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 12, 0);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 16, vc);
        seg.set(ValueLayout.JAVA_INT_UNALIGNED, 20, dc);
        int p = 24;
        for (int i = 0; i < vc * 8; i++) {
            seg.set(ValueLayout.JAVA_FLOAT_UNALIGNED, p, OUT[i]);
            p += 4;
        }
        for (int i = 0; i < dc * 7; i++) {
            seg.set(ValueLayout.JAVA_INT_UNALIGNED, p, DRAWS[i]);
            p += 4;
        }
        VrHost.ringRecord(offset, record);
    }

    /** 收集一个 GUI 元素的顶点（addVertex / setColor / setUv 协议）。 */
    private static final class Capture implements VertexConsumer {
        private float x;
        private float y;
        private float z;
        private float u;
        private float v;
        private float r = 1.0f;
        private float g = 1.0f;
        private float b = 1.0f;
        private float a = 1.0f;
        private boolean pending;

        void begin() {
            pending = false;
        }

        private void flush() {
            if (!pending) {
                return;
            }
            pending = false;
            if (scratchVerts >= MAX_VERTS) {
                return;
            }
            int p = scratchVerts * 8;
            SCRATCH[p] = x;
            SCRATCH[p + 1] = y;
            SCRATCH[p + 2] = u;
            SCRATCH[p + 3] = v;
            SCRATCH[p + 4] = r;
            SCRATCH[p + 5] = g;
            SCRATCH[p + 6] = b;
            SCRATCH[p + 7] = a;
            scratchVerts++;
        }

        void finish() {
            flush();
        }

        @Override
        public VertexConsumer addVertex(float x, float y, float z) {
            flush();
            this.x = x;
            this.y = y;
            this.z = z;
            this.pending = true;
            return this;
        }

        @Override
        public VertexConsumer setColor(int r, int g, int b, int a) {
            this.r = r / 255.0f;
            this.g = g / 255.0f;
            this.b = b / 255.0f;
            this.a = a / 255.0f;
            return this;
        }

        @Override
        public VertexConsumer setColor(int argb) {
            return setColor((argb >> 16) & 0xFF, (argb >> 8) & 0xFF, argb & 0xFF,
                    (argb >>> 24) & 0xFF);
        }

        @Override
        public VertexConsumer setUv(float u, float v) {
            this.u = u;
            this.v = v;
            return this;
        }

        @Override
        public VertexConsumer setUv1(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setUv2(int u, int v) {
            return this;
        }

        @Override
        public VertexConsumer setNormal(float x, float y, float z) {
            return this;
        }

        @Override
        public VertexConsumer setLineWidth(float width) {
            return this;
        }
    }
}
