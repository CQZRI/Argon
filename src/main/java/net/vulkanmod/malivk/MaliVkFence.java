package net.vulkanmod.malivk;

import com.mojang.blaze3d.buffers.GpuFence;

final class MaliVkFence implements GpuFence {
    private final MaliVkCommandEncoder encoder;
    private final long submitSerial;
    private boolean completed;

    MaliVkFence(MaliVkCommandEncoder encoder, long submitSerial) {
        this.encoder = encoder;
        this.submitSerial = submitSerial;
    }

    @Override public boolean awaitCompletion(long timeout) {
        if (!completed) completed = encoder.awaitSubmitCompletion(submitSerial, timeout);
        return completed;
    }

    @Override public void close() { completed = true; }
}
