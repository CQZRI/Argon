package net.vulkanmod.vklibrary;

import com.mojang.blaze3d.buffers.GpuFence;

final class VkLibraryFence implements GpuFence {
    private final VkLibraryCommandEncoder encoder;
    private final long submitSerial;
    private boolean completed;

    VkLibraryFence(VkLibraryCommandEncoder encoder, long submitSerial) {
        this.encoder = encoder;
        this.submitSerial = submitSerial;
    }

    @Override public boolean awaitCompletion(long timeout) {
        if (!completed) completed = encoder.awaitSubmitCompletion(submitSerial, timeout);
        return completed;
    }

    @Override public void close() { completed = true; }
}
