/*
 * Decompiled with CFR 0.152.
 * 
 * Could not load the following classes:
 *  net.fabricmc.fabric.api.client.renderer.v1.mesh.Mesh
 */
package net.vulkanmod.render.chunk.build.frapi.mesh;

import net.fabricmc.fabric.api.client.renderer.v1.mesh.Mesh;
import net.vulkanmod.render.chunk.build.frapi.mesh.MeshViewImpl;

public class MeshImpl
extends MeshViewImpl
implements Mesh {
    public MeshImpl(int[] data) {
        this.data = data;
        this.limit = data.length;
    }
}

