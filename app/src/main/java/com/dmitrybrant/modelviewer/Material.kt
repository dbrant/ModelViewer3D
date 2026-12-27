package com.dmitrybrant.modelviewer

import kotlin.math.pow

/*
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

/**
 * Surface properties of a model (or part of a model), such as those defined in OBJ material
 * libraries. Colors are RGB, with components from 0 to 1.
 */
class Material(val name: String = "") {
    var diffuseColor = floatArrayOf(0.8f, 0.8f, 0.8f)
    var specularColor = floatArrayOf(0f, 0f, 0f)
    var emissiveColor = floatArrayOf(0f, 0f, 0f)
    var shininess = 1f
    var opacity = 1f

    /** How the material is lit: 0 = not at all (constant color), 1 = diffuse only, 2 = diffuse and specular. */
    var lighting = LIGHTING_SPECULAR

    /** Encoded image (e.g. PNG or JPEG) to use as the diffuse texture, which is multiplied by the diffuse color. */
    var diffuseTexture: ByteArray? = null
    var diffuseTextureName: String? = null

    /** Scale and offset that are applied to texture coordinates. */
    var textureScale = floatArrayOf(1f, 1f)
    var textureOffset = floatArrayOf(0f, 0f)

    /** How the alpha of the diffuse color (the opacity, times the alpha of the texture) is used. */
    var alphaMode = AlphaMode.AUTO

    /** With [AlphaMode.MASK], the alpha at or above which the material is shown. */
    var alphaCutoff = 0.5f

    /**
     * Sets the highlight to approximate that of a physically based material with the given
     * reflectance (at normal incidence, in linear RGB) and roughness.
     */
    fun setHighlight(reflectance: DoubleArray, roughness: Double) {
        val r = roughness.coerceIn(0.05, 1.0)
        val exponent = (2 / r.pow(4) - 2).coerceIn(1.0, 256.0)
        // A sharper highlight is brighter, since it reflects the same amount of light (as in normalized
        // Blinn-Phong), and the highlights of rough materials fade away, since they're spread so widely
        // that they'd only brighten the whole material. The highlight is added to colors that are sRGB,
        // to which a small linear amount adds about the same amount.
        val scale = (exponent + 8) / 8 * (1 - r * r)
        specularColor = FloatArray(3) { (reflectance[it] * scale).coerceIn(0.0, 1.0).toFloat() }
        shininess = exponent.toFloat()
    }

    enum class AlphaMode {
        /** The material is blended if it's partly transparent (in its opacity or its texture). */
        AUTO,
        /** The material is opaque, whatever its alpha. */
        OPAQUE,
        /** The material is shown (opaquely) only where its alpha is at least the [alphaCutoff]. */
        MASK,
        /** The material is blended. */
        BLEND
    }

    companion object {
        const val LIGHTING_NONE = 0
        const val LIGHTING_DIFFUSE = 1
        const val LIGHTING_SPECULAR = 2

        /** A moderate highlight, for materials whose highlight isn't known. */
        const val DEFAULT_SPECULAR = 0.2f
        const val DEFAULT_SHININESS = 20f
        private const val DIELECTRIC_REFLECTANCE = 0.04

        /** Reflectance of a material: metals reflect their own color, and others reflect about 4% of light, of all colors. */
        fun reflectance(baseColor: DoubleArray, metallic: Double) =
            DoubleArray(3) { DIELECTRIC_REFLECTANCE + (baseColor[it] - DIELECTRIC_REFLECTANCE) * metallic }

        /** Converts a component of a linear color to that of an sRGB color. */
        fun linearToSrgb(value: Double): Double {
            val v = value.coerceIn(0.0, 1.0)
            return if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055
        }

        /** Material for models whose colors come only from their vertex colors. */
        fun forVertexColors() = Material().apply {
            diffuseColor = floatArrayOf(1f, 1f, 1f)
            specularColor = floatArrayOf(0.2f, 0.2f, 0.2f)
            shininess = 20f
        }
    }
}

/**
 * A range of a mesh's triangles that are drawn with the given material. The range is in terms of
 * indices if the mesh has an index buffer, or vertices otherwise.
 */
class MeshPart(val material: Material, val first: Int, val count: Int)
