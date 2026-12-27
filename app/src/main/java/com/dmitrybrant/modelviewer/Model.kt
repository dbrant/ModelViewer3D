package com.dmitrybrant.modelviewer

import android.opengl.Matrix
import kotlin.math.max
import kotlin.math.sqrt

/*
* Copyright 2017 Dmitry Brant. All rights reserved.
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
abstract class Model {

    // Center of mass to be populated by subclasses
    protected var centerMassX = 0f
    protected var centerMassY = 0f
    protected var centerMassZ = 0f

    var floorOffset = 0f
        protected set

    /** Radius of a sphere around the center of mass that contains the whole model, once it's scaled to its bounds. */
    var boundingRadius = 0f
        private set

    var title = ""

    protected var glProgram = -1

    var modelMatrix = FloatArray(16)
        protected set

    protected var mvMatrix = FloatArray(16)
    protected var mvpMatrix = FloatArray(16)

    protected var maxX = Float.MIN_VALUE
    protected var maxY = Float.MIN_VALUE
    protected var maxZ = Float.MIN_VALUE
    protected var minX = Float.MAX_VALUE
    protected var minY = Float.MAX_VALUE
    protected var minZ = Float.MAX_VALUE

    /**
     * Creates the model's GL objects. This is called whenever a new GL context is created, such as when
     * entering or leaving VR mode. Any objects from before belonged to another context, and are already
     * gone, so they must not be deleted: their IDs may now belong to something else in the new context.
     */
    open fun setup(boundSize: Float) {
        initModelMatrix(boundSize)
    }

    protected open fun initModelMatrix(boundSize: Float) {
        initModelMatrix(boundSize, 0.0f, 0.0f, 0.0f)
    }

    protected fun initModelMatrix(boundSize: Float, rotateX: Float, rotateY: Float, rotateZ: Float) {
        Matrix.setIdentityM(modelMatrix, 0)
        Matrix.rotateM(modelMatrix, 0, rotateX, 1.0f, 0.0f, 0.0f)
        Matrix.rotateM(modelMatrix, 0, rotateY, 0.0f, 1.0f, 0.0f)
        Matrix.rotateM(modelMatrix, 0, rotateZ, 0.0f, 0.0f, 1.0f)
        scaleModelMatrixToBounds(boundSize)
        Matrix.translateM(modelMatrix, 0, -centerMassX, -centerMassY, -centerMassZ)
        val scale = getBoundScale(boundSize).takeIf { it != 0f } ?: 1f
        val dx = max(maxX - centerMassX, centerMassX - minX)
        val dy = max(maxY - centerMassY, centerMassY - minY)
        val dz = max(maxZ - centerMassZ, centerMassZ - minZ)
        boundingRadius = sqrt(dx * dx + dy * dy + dz * dz) / scale
    }

    abstract fun draw(viewMatrix: FloatArray, projectionMatrix: FloatArray, light: Light)

    protected fun adjustMaxMin(x: Float, y: Float, z: Float) {
        if (x > maxX) {
            maxX = x
        }
        if (y > maxY) {
            maxY = y
        }
        if (z > maxZ) {
            maxZ = z
        }
        if (x < minX) {
            minX = x
        }
        if (y < minY) {
            minY = y
        }
        if (z < minZ) {
            minZ = z
        }
    }

    protected fun getBoundScale(boundSize: Float): Float {
        val scaleX = (maxX - minX) / boundSize
        val scaleY = (maxY - minY) / boundSize
        val scaleZ = (maxZ - minZ) / boundSize
        var scale = scaleX
        if (scaleY > scale) {
            scale = scaleY
        }
        if (scaleZ > scale) {
            scale = scaleZ
        }
        return scale
    }

    private fun scaleModelMatrixToBounds(boundSize: Float) {
        var scale = getBoundScale(boundSize)
        if (scale != 0f) {
            scale = 1f / scale
            Matrix.scaleM(modelMatrix, 0, scale, scale, scale)
        }
    }
}
