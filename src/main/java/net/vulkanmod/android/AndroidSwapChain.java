package net.vulkanmod.android;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.lwjgl.vulkan.VkSurfaceCapabilitiesKHR;

public class AndroidSwapChain {
    public static int currentTransform;
    public static Matrix4f preRotateMat;
    public static boolean hasPreRotation;
    public static Extent extent;

    public static void setupTransform(VkSurfaceCapabilitiesKHR capabilities) {
        currentTransform = capabilities.currentTransform();
        float rotationAngle = 0.0f;
        hasPreRotation = (currentTransform &= 0xE) != 0;
    }

    public static void applyPreRotation(Matrix4f projection) {
        preRotateMat.mul((Matrix4fc)projection, projection);
    }

    public static Extent getTransformExtent(int width, int height) {
        switch (currentTransform) {
            case 2: 
            case 8: {
                AndroidSwapChain.extent.width = height;
                AndroidSwapChain.extent.height = width;
                break;
            }
            default: {
                AndroidSwapChain.extent.width = width;
                AndroidSwapChain.extent.height = height;
            }
        }
        return extent;
    }

    public static Extent getTransformExtent(int framebufferWidth, int framebufferHeight, int x, int y, int width, int height) {
        switch (currentTransform) {
            case 2: {
                AndroidSwapChain.extent.x = framebufferWidth - height - y;
                AndroidSwapChain.extent.y = x;
                AndroidSwapChain.extent.width = height;
                AndroidSwapChain.extent.height = width;
                break;
            }
            case 4: {
                AndroidSwapChain.extent.x = framebufferWidth - width - x;
                AndroidSwapChain.extent.y = framebufferHeight - height - y;
                AndroidSwapChain.extent.width = width;
                AndroidSwapChain.extent.height = height;
                break;
            }
            case 8: {
                AndroidSwapChain.extent.x = y;
                AndroidSwapChain.extent.y = framebufferWidth - width - x;
                AndroidSwapChain.extent.width = height;
                AndroidSwapChain.extent.height = width;
                break;
            }
            default: {
                AndroidSwapChain.extent.x = x;
                AndroidSwapChain.extent.y = y;
                AndroidSwapChain.extent.width = width;
                AndroidSwapChain.extent.height = height;
            }
        }
        return extent;
    }

    static {
        preRotateMat = new Matrix4f();
        hasPreRotation = false;
        extent = new Extent();
    }

    public static class Extent {
        public int x;
        public int y;
        public int width;
        public int height;
    }
}

