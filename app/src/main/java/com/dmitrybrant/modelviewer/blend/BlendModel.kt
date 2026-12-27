package com.dmitrybrant.modelviewer.blend

import com.dmitrybrant.modelviewer.MeshModel
import com.dmitrybrant.modelviewer.MeshPart
import com.dmitrybrant.modelviewer.ModelResources
import java.io.InputStream

/*
* Displays the current scene of a Blender (.blend) file: its meshes, with an approximation of their
* materials. Textures may be packed into the file, or in separate files, which are opened from the
* given resources. The scene is shown as of the frame at which the file was saved.
*
* Copyright 2026 Dmitry Brant. All rights reserved.
*
* Licensed under the Apache License, Version 2.0 (the "License");
* you may not use this file except in compliance with the License.
* You may obtain a copy of the License at
*
*   http://www.apache.org/licenses/LICENSE-2.0
*
* Unless required by applicable law or agreed to in writing, software
* distributed under the License is distributed on an "AS IS" BASIS,
* WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
* See the License for the specific language governing permissions and
* limitations under the License.
*/
class BlendModel(inputStream: InputStream, resources: ModelResources? = null) : MeshModel() {
    init {
        setMesh(BlendScene(BlendFile.read(inputStream), resources).build())
    }

    private fun setMesh(mesh: BlendScene.Mesh) {
        vertexCount = mesh.vertexCount
        val positions = mesh.positions
        var sumX = 0.0
        var sumY = 0.0
        var sumZ = 0.0
        for (i in 0 until vertexCount) {
            val x = positions.get(i * 3)
            val y = positions.get(i * 3 + 1)
            val z = positions.get(i * 3 + 2)
            adjustMaxMin(x, y, z)
            sumX += x
            sumY += y
            sumZ += z
        }
        centerMassX = (sumX / vertexCount).toFloat()
        centerMassY = (sumY / vertexCount).toFloat()
        centerMassZ = (sumZ / vertexCount).toFloat()

        vertexBuffer = positions
        normalBuffer = mesh.normals
        texCoordBuffer = mesh.texCoords
        colorBuffer = mesh.colors
        indexBuffer = mesh.indices
        // Blender shows both sides of faces, so models often have some that are inside out.
        isDoubleSided = true
        indexCount = mesh.triangleCount * 3
        parts = mesh.parts.map { MeshPart(it.material, it.firstTriangle * 3, it.triangleCount * 3) }
    }

    public override fun initModelMatrix(boundSize: Float) {
        // The scene is converted to have the Y axis up, as in OBJ files.
        val yRotation = 180f
        initModelMatrix(boundSize, 0.0f, yRotation, 0.0f)
        var scale = getBoundScale(boundSize)
        if (scale == 0.0f) {
            scale = 1.0f
        }
        floorOffset = (minY - centerMassY) / scale
    }
}
