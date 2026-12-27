package com.dmitrybrant.modelviewer.blend

import com.dmitrybrant.modelviewer.Material
import com.dmitrybrant.modelviewer.ModelResources
import com.dmitrybrant.modelviewer.blend.BlendFile.Block
import com.dmitrybrant.modelviewer.blend.BlendFile.Struct
import java.io.IOException
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/*
* Interprets the materials of a Blender file. Materials are networks of nodes, which can compute
* anything, so they're approximated: by following the connections back from the output to find the
* color (or image) that the material mostly consists of, along with its roughness, transparency,
* and emission. Materials without nodes have those as plain settings (as in Blender's internal
* renderer, before 2.8).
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
class BlendMaterials(private val file: BlendFile, private val resources: ModelResources?) {
    /** A material, and the names of the layers of the mesh that it uses (which are empty for the mesh's default ones). */
    class Result(val material: Material, val uvMap: String, val colorLayer: String?)

    private val results = HashMap<Struct, Result>()
    private val images = HashMap<Struct, ByteArray?>()

    /** Material for faces that have none. */
    val default = Result(Material().apply {
        diffuseColor = srgb(DoubleArray(3) { DEFAULT_COLOR })
        setHighlight(Material.reflectance(DoubleArray(3) { DEFAULT_COLOR }, 0.0), DEFAULT_ROUGHNESS)
    }, "", null)

    fun get(material: Struct): Result = results.getOrPut(material) {
        val tree = material.target("nodetree")
        val usesNodes = tree != null && (file.version >= 500 || material.int("use_nodes") != 0)
        val surface = if (usesNodes) NodeTree(tree).surface() else null
        when {
            surface != null -> convert(material, surface)
            material.has("mode") -> convertInternal(material)
            else -> convert(material, Surface(Color(rgb(material, "r", "g", "b"))).apply {
                metallic = material.number("metallic")
                roughness = material.number("roughness")
            })
        }
    }

    /** A color (linear RGB), which may be multiplied by an image or by the colors of the mesh. */
    private class Color(val rgb: DoubleArray, val image: Struct? = null, val colorLayer: String? = null, val uvMap: String = "",
                        val scale: DoubleArray = doubleArrayOf(1.0, 1.0), val offset: DoubleArray = doubleArrayOf(0.0, 0.0)) {
        val isVarying get() = image != null || colorLayer != null

        fun withColor(rgb: DoubleArray) = Color(rgb, image, colorLayer, uvMap, scale, offset)
    }

    private class Surface(var color: Color) {
        var metallic = 0.0
        var roughness = 1.0
        var emission = DoubleArray(3)
        var alpha = 1.0
        /** Whether the alpha of the color's image makes the surface transparent. */
        var usesImageAlpha = false
        /** Whether the color is emitted, instead of being lit. */
        var isEmissive = false
    }

    private fun convert(source: Struct, surface: Surface): Result {
        val material = Material(source.idName)
        val color = surface.color
        material.diffuseColor = srgb(color.rgb)
        material.setHighlight(Material.reflectance(color.rgb, surface.metallic.coerceIn(0.0, 1.0)), surface.roughness)
        material.emissiveColor = srgb(surface.emission)
        material.opacity = surface.alpha.toFloat().coerceIn(0f, 1f)
        if (surface.isEmissive) {
            material.lighting = Material.LIGHTING_NONE
        }
        setImage(material, color)
        if (color.image != null && material.diffuseTexture == null) {
            // The image isn't available, so all that's left is the color that it's multiplied by, if any.
            material.diffuseColor = srgb(DoubleArray(3) { color.rgb[it] * DEFAULT_COLOR })
        }
        material.alphaMode = when {
            surface.usesImageAlpha && material.diffuseTexture != null -> {
                // Since 4.2, materials are either blended or dithered, and before, there were several methods.
                val isBlended = if (source.has("surface_render_method")) source.int("surface_render_method") == RENDER_BLENDED else
                    source.int("blend_method") == BLEND_METHOD_BLEND
                if (isBlended) Material.AlphaMode.BLEND else Material.AlphaMode.MASK
            }
            material.opacity < 1 -> Material.AlphaMode.BLEND
            else -> Material.AlphaMode.OPAQUE
        }
        return Result(material, color.uvMap, color.colorLayer)
    }

    private fun setImage(material: Material, color: Color) {
        val image = color.image ?: return
        material.diffuseTexture = imageData(image) ?: return
        material.diffuseTextureName = image.idName
        material.textureScale = FloatArray(2) { color.scale[it].toFloat() }
        material.textureOffset = FloatArray(2) { color.offset[it].toFloat() }
    }

    /** Converts a material of Blender's internal renderer. */
    private fun convertInternal(source: Struct): Result {
        val material = Material(source.idName)
        val mode = source.int("mode")
        var color = DoubleArray(3) { rgb(source, "r", "g", "b")[it] * (if (source.has("ref")) source.number("ref") else 1.0) }
        val specular = rgb(source, "specr", "specg", "specb")
        // Colors have been linear since 2.5.
        val convert: (DoubleArray) -> FloatArray = if (file.version >= 250) ::srgb else { rgb -> FloatArray(3) { rgb[it].toFloat().coerceIn(0f, 1f) } }
        material.specularColor = FloatArray(3) { (specular[it] * source.number("spec")).toFloat().coerceIn(0f, 1f) }
        material.shininess = source.number("har").toFloat().coerceAtLeast(1f)
        val emission = source.number("emit")
        material.emissiveColor = convert(DoubleArray(3) { color[it] * emission })
        if (mode and MODE_SHADELESS != 0) {
            material.lighting = Material.LIGHTING_NONE
        }
        val transparentModes = if (file.version >= 250) MODE_TRANSPARENT else MODE_Z_TRANSPARENT or MODE_RAY_TRANSPARENT
        val isTransparent = mode and transparentModes != 0
        if (isTransparent) {
            material.opacity = source.number("alpha").toFloat().coerceIn(0f, 1f)
        }

        var uvMap = ""
        var hasImageAlpha = false
        for ((i, block) in source.pointers("mtex").withIndex()) {
            val slot = block?.struct() ?: continue
            val texture = slot.target("tex") ?: continue
            if (source.int("septex") and (1 shl i) != 0 || slot.int("mapto") and MAP_TO_COLOR == 0 || texture.int("type") != TEXTURE_IMAGE) {
                continue
            }
            val size = slot.vector("size", 1.0)
            val offset = slot.vector("ofs")
            // The scale is about the center of the image.
            val mapped = Color(color, texture.target("ima"), scale = doubleArrayOf(size[0], size[1]),
                offset = doubleArrayOf(offset[0] + (1 - size[0]) / 2, offset[1] + (1 - size[1]) / 2))
            setImage(material, mapped)
            if (material.diffuseTexture != null) {
                if (slot.int("blendtype") != TEXTURE_MULTIPLY) {
                    color = doubleArrayOf(1.0, 1.0, 1.0)
                }
                uvMap = slot.string("uvname")
                if (isTransparent && slot.int("mapto") and MAP_TO_ALPHA != 0) {
                    // The texture replaces the alpha.
                    hasImageAlpha = true
                    material.opacity = 1f
                }
                break
            }
        }
        material.diffuseColor = convert(color)
        material.alphaMode = if (hasImageAlpha || material.opacity < 1) Material.AlphaMode.BLEND else Material.AlphaMode.OPAQUE
        val usesVertexColors = mode and (MODE_VERTEX_COLOR_LIGHT or MODE_VERTEX_COLOR_PAINT) != 0
        return Result(material, uvMap, if (usesVertexColors) "" else null)
    }

    /** The encoded image, which is either packed into the file, or in a separate file. */
    private fun imageData(image: Struct): ByteArray? {
        // Images that aren't found are remembered too, so that they're only looked for once.
        if (image !in images) {
            images[image] = packedData(image) ?: openFile(image)
        }
        return images[image]
    }

    private fun packedData(image: Struct): ByteArray? {
        val packed = image.list("packedfiles").firstNotNullOfOrNull { it.target("packedfile") } ?: image.target("packedfile") ?: return null
        val data = packed.pointer("data")?.bytes?.array() ?: return null
        val size = packed.int("size")
        return if (size in 1 until data.size) data.copyOf(size) else data
    }

    private fun openFile(image: Struct): ByteArray? {
        // Paths that start with "//" are relative to the Blender file. Tiled images have a file for each tile, of which the first is used.
        val path = image.string("name").removePrefix("//").replace("<UDIM>", FIRST_TILE)
        if (path.isBlank() || image.int("source") !in setOf(IMAGE_FILE, IMAGE_SEQUENCE, IMAGE_TILED)) {
            return null
        }
        return try {
            resources?.open(path)?.use { it.readBytes() }
        } catch (e: IOException) {
            null
        }
    }

    /** A tree of nodes. The tree of a group also has the node that stands for the group, in the tree that uses it. */
    private inner class NodeTree(tree: Struct, private val groupNode: Struct? = null, private val parent: NodeTree? = null, private val depth: Int = 0) {
        private val nodes = tree.list("nodes")
        private val linksBySocket = HashMap<Block, Link>()
        private val groups = HashMap<Struct, NodeTree?>()

        init {
            for (link in tree.list("links")) {
                if (link.int("flag") and LINK_MUTED != 0) {
                    continue
                }
                val node = link.target("fromnode") ?: continue
                val from = link.target("fromsock") ?: continue
                linksBySocket[link.pointer("tosock") ?: continue] = Link(node, from)
            }
        }

        fun surface(): Surface? {
            val outputs = nodes.filter { it.string("idname") == "ShaderNodeOutputMaterial" }
            val output = outputs.firstOrNull { it.int("flag") and NODE_ACTIVE_OUTPUT != 0 } ?: outputs.firstOrNull() ?: return null
            return surface(Input(this, input(output, "Surface") ?: return null), 0)
        }

        fun input(node: Struct, vararg names: String): Struct? {
            val inputs = node.list("inputs")
            return names.firstNotNullOfOrNull { name -> inputs.firstOrNull { it.string("name") == name } }
        }

        /**
         * Finds the node that's connected to an input, by passing through nodes that have no effect,
         * and into and out of groups. If there's none, the value is that of the input that's returned.
         */
        fun resolve(input: Input, steps: Int = 0): Input {
            val link = input.tree.linksBySocket[input.socket.block] ?: return input
            val source = Input(input.tree, input.socket, link.node, link.socket)
            if (steps > MAX_DEPTH) {
                return source
            }
            val tree = input.tree
            val type = link.node.string("idname")
            if (type == "NodeReroute" || link.node.int("flag") and NODE_MUTED != 0) {
                // A muted node passes on its first input of the same type.
                val next = link.node.list("inputs").firstOrNull { it.int("type") == link.socket.int("type") } ?: return source
                return resolve(Input(tree, next), steps + 1)
            }
            if (type == "NodeGroupInput") {
                val group = tree.groupNode ?: return source
                val outer = group.list("inputs").firstOrNull { it.string("identifier") == link.socket.string("identifier") } ?: return source
                return resolve(Input(tree.parent ?: return source, outer), steps + 1)
            }
            if (type == "ShaderNodeGroup") {
                val inner = tree.group(link.node) ?: return source
                val outputs = inner.nodes.filter { it.string("idname") == "NodeGroupOutput" }
                val output = outputs.firstOrNull { it.int("flag") and NODE_ACTIVE_OUTPUT != 0 } ?: outputs.firstOrNull() ?: return source
                val socket = output.list("inputs").firstOrNull { it.string("identifier") == link.socket.string("identifier") } ?: return source
                return resolve(Input(inner, socket), steps + 1)
            }
            return source
        }

        private fun group(node: Struct): NodeTree? = groups.getOrPut(node) {
            if (depth > MAX_GROUP_DEPTH) null else
                node.target("id")?.takeIf { it.has("nodes") }?.let { NodeTree(it, node, this, depth + 1) }
        }
    }

    private class Link(val node: Struct, val socket: Struct)

    /** An input of a node, along with the node that's connected to it (and the output that it's connected to), if any. */
    private class Input(val tree: NodeTree, val socket: Struct, val node: Struct? = null, val output: Struct? = null) {
        fun number() = socketValue(socket)?.number("value") ?: 0.0

        fun rgb() = socketValue(socket)?.numbers("value")?.takeIf { it.size >= 3 }?.copyOf(3) ?: DoubleArray(3) { number() }
    }

    private fun NodeTree.find(node: Struct, vararg names: String): Input? = input(node, *names)?.let { resolve(Input(this, it)) }

    private fun surface(input: Input, depth: Int): Surface? {
        val source = input.tree.resolve(input)
        val node = source.node ?: return null
        val tree = source.tree
        if (depth > MAX_DEPTH) {
            return null
        }
        fun color(vararg names: String) = tree.find(node, *names)?.let { color(it, depth + 1) } ?: Color(DoubleArray(3) { DEFAULT_COLOR })
        fun number(default: Double, vararg names: String) = tree.find(node, *names)?.let { scalar(it, depth + 1) } ?: default
        when (node.string("idname")) {
            "ShaderNodeBsdfPrincipled" -> return Surface(color("Base Color")).apply {
                metallic = number(0.0, "Metallic")
                roughness = number(DEFAULT_ROUGHNESS, "Roughness")
                // Glass is mostly the color of what's behind it.
                val transmission = number(0.0, "Transmission Weight", "Transmission")
                tree.find(node, "Alpha")?.let { setAlpha(this, it, depth + 1) }
                alpha *= 1 - transmission.coerceIn(0.0, 1.0) * (1 - GLASS_OPACITY)
                val strength = number(1.0, "Emission Strength")
                val emitted = tree.find(node, "Emission Color", "Emission")?.let { color(it, depth + 1) }
                if (emitted != null && strength > 0) {
                    if (emitted.isVarying && !color.isVarying && (0 until 3).all { color.rgb[it] < DARK }) {
                        color = emitted
                        isEmissive = true
                    } else if (!emitted.isVarying) {
                        emission = DoubleArray(3) { emitted.rgb[it] * strength }
                    }
                }
            }
            "ShaderNodeBsdfDiffuse", "ShaderNodeSubsurfaceScattering", "ShaderNodeBsdfTranslucent", "ShaderNodeBsdfVelvet",
            "ShaderNodeBsdfSheen", "ShaderNodeBsdfToon", "ShaderNodeBsdfHair", "ShaderNodeBsdfHairPrincipled" -> return Surface(color("Color"))
            "ShaderNodeEeveeSpecular" -> return Surface(color("Base Color")).apply { roughness = number(DEFAULT_ROUGHNESS, "Roughness") }
            // The type of a metal's color is new in 4.3, as is its node.
            "ShaderNodeBsdfGlossy", "ShaderNodeBsdfAnisotropic", "ShaderNodeBsdfMetallic" -> return Surface(color("Color", "Base Color")).apply {
                metallic = 1.0
                roughness = perceptualRoughness(number(DEFAULT_ROUGHNESS, "Roughness"))
            }
            "ShaderNodeBsdfGlass", "ShaderNodeBsdfRefraction" -> return Surface(color("Color")).apply {
                roughness = perceptualRoughness(number(0.0, "Roughness"))
                alpha = GLASS_OPACITY
            }
            "ShaderNodeBsdfTransparent" -> return Surface(color("Color")).apply { alpha = 0.0 }
            "ShaderNodeHoldout" -> return Surface(Color(DoubleArray(3)))
            "ShaderNodeEmission", "ShaderNodeBackground" -> {
                val color = color("Color")
                val strength = number(1.0, "Strength")
                return Surface(color.withColor(DoubleArray(3) { color.rgb[it] * strength })).apply { isEmissive = true }
            }
            "ShaderNodeMixShader" -> {
                val inputs = node.list("inputs")
                val first = inputs.getOrNull(1)?.let { surface(Input(tree, it), depth + 1) }
                val second = inputs.getOrNull(2)?.let { surface(Input(tree, it), depth + 1) }
                if (first == null || second == null) {
                    return first ?: second
                }
                val factor = inputs[0].let { tree.resolve(Input(tree, it)) }
                return mix(first, second, factor, depth)
            }
            "ShaderNodeAddShader" -> {
                val inputs = node.list("inputs").mapNotNull { surface(Input(tree, it), depth + 1) }
                return if (inputs.size < 2) inputs.firstOrNull() else add(inputs[0], inputs[1])
            }
        }
        return null
    }

    /** Before 2.8, the roughness of these nodes was the square of what it is now. */
    private fun perceptualRoughness(roughness: Double) = if (file.version < 280) sqrt(roughness.coerceAtLeast(0.0)) else roughness

    private fun mix(first: Surface, second: Surface, factorInput: Input, depth: Int): Surface {
        // Mixing with a transparent surface is how cutouts are made, with the alpha of an image as the factor.
        if (first.alpha == 0.0 || second.alpha == 0.0) {
            val visible = if (first.alpha == 0.0) second else first
            val alpha = Surface(visible.color)
            setAlpha(alpha, factorInput, depth + 1)
            visible.usesImageAlpha = visible.usesImageAlpha || alpha.usesImageAlpha
            visible.alpha *= if (first.alpha == 0.0) alpha.alpha else if (alpha.usesImageAlpha) 1.0 else 1 - alpha.alpha
            return visible
        }
        val f = (scalar(factorInput, depth + 1) ?: 0.5).coerceIn(0.0, 1.0)
        val main = if (f > 0.5) second else first
        val other = if (f > 0.5) first else second
        // Emission is what's added to the surface that's lit.
        if (first.isEmissive != second.isEmissive) {
            val lit = if (first.isEmissive) second else first
            val emitted = if (first.isEmissive) first else second
            val amount = if (first.isEmissive) 1 - f else f
            if (amount >= EMISSIVE_THRESHOLD) {
                return emitted
            }
            if (!emitted.color.isVarying) {
                lit.emission = DoubleArray(3) { lit.emission[it] + emitted.color.rgb[it] * amount }
            }
            return lit
        }
        return Surface(mix(first.color, second.color, f)).apply {
            metallic = first.metallic * (1 - f) + second.metallic * f
            roughness = main.roughness
            emission = DoubleArray(3) { first.emission[it] * (1 - f) + second.emission[it] * f }
            alpha = first.alpha * (1 - f) + second.alpha * f
            usesImageAlpha = main.usesImageAlpha || other.usesImageAlpha
            isEmissive = main.isEmissive
        }
    }

    private fun add(first: Surface, second: Surface): Surface {
        if (first.isEmissive != second.isEmissive) {
            val lit = if (first.isEmissive) second else first
            val emitted = if (first.isEmissive) first else second
            if (!emitted.color.isVarying) {
                lit.emission = DoubleArray(3) { lit.emission[it] + emitted.color.rgb[it] }
            }
            return lit
        }
        // Light that passes through is added to the light of the other surface.
        if (first.alpha == 0.0 || second.alpha == 0.0) {
            return (if (first.alpha == 0.0) second else first).apply { alpha *= 0.5 }
        }
        val main = if (second.color.isVarying && !first.color.isVarying) second else first
        val other = if (main === first) second else first
        if (!main.color.isVarying) {
            main.color = Color(DoubleArray(3) { min(first.color.rgb[it] + second.color.rgb[it], 1.0) })
        }
        main.roughness = min(main.roughness, other.roughness)
        main.metallic = main.metallic * 0.5 + other.metallic * 0.5
        return main
    }

    private fun mix(first: Color, second: Color, factor: Double): Color {
        // Only one image can be shown, so it's that of whichever has one, or has more of it.
        if (first.isVarying || second.isVarying) {
            return if (first.isVarying && (!second.isVarying || factor <= 0.5)) first else second
        }
        return Color(DoubleArray(3) { first.rgb[it] * (1 - factor) + second.rgb[it] * factor })
    }

    private fun setAlpha(surface: Surface, input: Input, depth: Int) {
        val image = imageSource(input, depth)
        if (image != null) {
            // The alpha of another image than that of the color can't be shown.
            surface.usesImageAlpha = image == surface.color.image && input.output?.string("name") == "Alpha" || surface.usesImageAlpha
        } else {
            surface.alpha *= (scalar(input, depth) ?: 1.0).coerceIn(0.0, 1.0)
        }
    }

    /** The image that a value comes from, directly or through nodes that adjust it. */
    private fun imageSource(input: Input, depth: Int): Struct? {
        val node = input.node ?: return null
        if (node.string("idname") == "ShaderNodeTexImage") {
            return node.target("id")
        }
        if (depth > MAX_DEPTH) {
            return null
        }
        return when (node.string("idname")) {
            "ShaderNodeMath", "ShaderNodeValToRGB", "ShaderNodeInvert", "ShaderNodeRGBToBW", "ShaderNodeSeparateColor", "ShaderNodeSeparateRGB",
            "ShaderNodeClamp", "ShaderNodeMapRange" ->
                node.list("inputs").firstNotNullOfOrNull { imageSource(input.tree.resolve(Input(input.tree, it)), depth + 1) }
            else -> null
        }
    }

    /** The value of an input, or null if it varies in ways that aren't known. */
    private fun scalar(input: Input, depth: Int): Double? {
        val node = input.node ?: return input.number()
        if (depth > MAX_DEPTH) {
            return null
        }
        fun operand(index: Int) = node.list("inputs").getOrNull(index)?.let { scalar(input.tree.resolve(Input(input.tree, it)), depth + 1) }
        return when (node.string("idname")) {
            "ShaderNodeValue" -> node.list("outputs").firstOrNull()?.let { socketValue(it) }?.number("value")
            // The angles at which these are small are those where most of a surface is seen.
            "ShaderNodeFresnel", "ShaderNodeLayerWeight" -> FACING_FRESNEL
            "ShaderNodeLightPath" -> if (input.output?.string("name") == "Is Camera Ray") 1.0 else 0.0
            "ShaderNodeMath" -> {
                val a = operand(0) ?: return null
                val b = operand(1) ?: return null
                when (node.int("custom1")) {
                    0 -> a + b
                    1 -> a - b
                    2 -> a * b
                    3 -> if (b != 0.0) a / b else 0.0
                    10 -> if (a >= 0) a.pow(b) else 0.0
                    12 -> min(a, b)
                    13 -> max(a, b)
                    15 -> if (a < b) 1.0 else 0.0
                    16 -> if (a > b) 1.0 else 0.0
                    else -> null
                }
            }
            "ShaderNodeRGB", "ShaderNodeValToRGB" -> color(input, depth).rgb.average()
            else -> null
        }
    }

    private fun color(input: Input, depth: Int): Color {
        val node = input.node ?: return Color(input.rgb())
        val tree = input.tree
        val unknown = Color(DoubleArray(3) { DEFAULT_COLOR })
        if (depth > MAX_DEPTH) {
            return unknown
        }
        fun input(vararg names: String) = tree.find(node, *names)?.let { color(it, depth + 1) }
        when (node.string("idname")) {
            "ShaderNodeRGB" -> {
                val value = node.list("outputs").firstOrNull()?.let { socketValue(it) }?.numbers("value")
                return if (value != null && value.size >= 3) Color(value.copyOf(3)) else unknown
            }
            "ShaderNodeTexImage" -> {
                val image = node.target("id") ?: return unknown
                return mapImage(tree, node, image, depth)
            }
            "ShaderNodeVertexColor" -> return Color(DoubleArray(3) { 1.0 }, colorLayer = node.target("storage")?.string("layer_name").orEmpty())
            "ShaderNodeAttribute" -> {
                val name = node.target("storage")?.string("name").orEmpty()
                return if (name.isEmpty()) unknown else Color(DoubleArray(3) { 1.0 }, colorLayer = name)
            }
            "ShaderNodeMixRGB" -> {
                val inputs = node.list("inputs").map { tree.resolve(Input(tree, it)) }
                return if (inputs.size < 3) unknown else blend(inputs[0], inputs[1], inputs[2], node.int("custom1"), depth)
            }
            "ShaderNodeMix" -> {
                // This node has inputs for every type of data that it can mix, of which those for colors are identified by these names.
                val inputs = node.list("inputs").associateBy { it.string("identifier") }
                fun find(name: String) = inputs[name]?.let { tree.resolve(Input(tree, it)) }
                return blend(find("Factor_Float") ?: return unknown, find("A_Color") ?: return unknown, find("B_Color") ?: return unknown,
                    node.target("storage")?.int("blend_type") ?: 0, depth)
            }
            "ShaderNodeValToRGB" -> {
                val factor = tree.find(node, "Fac", "Factor")?.let { scalar(it, depth + 1) } ?: 0.5
                return node.target("storage")?.let { colorRamp(it, factor) } ?: unknown
            }
            // These adjust a color, by amounts that are usually small.
            "ShaderNodeGamma", "ShaderNodeHueSaturation", "ShaderNodeBrightContrast", "ShaderNodeRGBCurve" -> return input("Color") ?: unknown
            "ShaderNodeInvert" -> {
                val color = input("Color") ?: return unknown
                return if (color.isVarying) color else Color(DoubleArray(3) { 1 - color.rgb[it] })
            }
            "ShaderNodeBlackbody" -> return Color(doubleArrayOf(1.0, 0.6, 0.3))
        }
        // Procedural textures are usually in between two colors.
        val first = input("Color1", "Color 1")
        val second = input("Color2", "Color 2")
        return if (first != null && second != null) mix(first, second, 0.5) else unknown
    }

    private fun blend(factorInput: Input, first: Input, second: Input, type: Int, depth: Int): Color {
        val factor = (scalar(factorInput, depth + 1) ?: 0.5).coerceIn(0.0, 1.0)
        val a = color(first, depth + 1)
        val b = color(second, depth + 1)
        if (type == BLEND_MULTIPLY) {
            if (a.isVarying && b.isVarying) {
                return if (a.image != null) a else b
            }
            val rgb = DoubleArray(3) { a.rgb[it] * (if (b.isVarying) b.rgb[it] else 1 - factor + factor * b.rgb[it]) }
            return (if (b.isVarying) b else a).withColor(rgb)
        }
        if (a.isVarying || b.isVarying) {
            // With other types than plain mixing, the second color adjusts the first one.
            return if (type == BLEND_MIX || !a.isVarying) mix(a, b, factor) else a
        }
        return Color(DoubleArray(3) {
            val x = a.rgb[it]
            val y = b.rgb[it]
            val result = when (type) {
                BLEND_ADD -> x + y
                BLEND_SUBTRACT -> x - y
                BLEND_SCREEN -> 1 - (1 - x) * (1 - y)
                BLEND_DIVIDE -> if (y != 0.0) x / y else x
                BLEND_DARKEN -> min(x, y)
                BLEND_LIGHTEN -> max(x, y)
                BLEND_MIX -> y
                else -> x
            }
            (x * (1 - factor) + result * factor).coerceIn(0.0, 1.0)
        })
    }

    private fun colorRamp(ramp: Struct, position: Double): Color? {
        val field = ramp.type.fields["data"] ?: return null
        val stopType = file.structType(field.type) ?: return null
        val stops = List(ramp.int("tot").coerceIn(0, field.length)) { Struct(ramp.block, stopType, ramp.offset + field.offset + it * stopType.size) }
        val next = stops.indexOfFirst { it.number("pos") >= position }
        if (stops.isEmpty() || next == 0) {
            return stops.firstOrNull()?.let { Color(rgb(it, "r", "g", "b")) }
        }
        if (next < 0) {
            return Color(rgb(stops.last(), "r", "g", "b"))
        }
        val start = stops[next - 1]
        val length = stops[next].number("pos") - start.number("pos")
        return mix(Color(rgb(start, "r", "g", "b")), Color(rgb(stops[next], "r", "g", "b")),
            if (length > 0) (position - start.number("pos")) / length else 0.0)
    }

    /** Finds which texture coordinates an image uses, and how they're scaled and moved. */
    private fun mapImage(tree: NodeTree, node: Struct, image: Struct, depth: Int): Color {
        val white = DoubleArray(3) { 1.0 }
        var scale = doubleArrayOf(1.0, 1.0)
        var offset = doubleArrayOf(0.0, 0.0)
        var source = tree.find(node, "Vector")
        val mapping = source?.node?.takeIf { it.string("idname") == "ShaderNodeMapping" }
        if (mapping != null) {
            // The settings of the mapping have been inputs since 2.81. Rotation isn't supported.
            val old = mapping.target("storage")
            val scaleInput = source.tree.find(mapping, "Scale")
            val location = source.tree.find(mapping, "Location")
            val s = (if (scaleInput != null) scaleInput.takeIf { it.node == null }?.rgb() else old?.vector("size", 1.0)) ?: white
            val l = (if (location != null) location.takeIf { it.node == null }?.rgb() else old?.vector("loc")) ?: DoubleArray(3)
            if (mapping.int("custom1") == MAPPING_TEXTURE) {
                // The inverse of the usual mapping.
                scale = DoubleArray(2) { if (s[it] != 0.0) 1 / s[it] else 1.0 }
                offset = DoubleArray(2) { -l[it] * scale[it] }
            } else {
                scale = doubleArrayOf(s[0], s[1])
                offset = doubleArrayOf(l[0], l[1])
            }
            source = source.tree.find(mapping, "Vector")
        }
        val uvMap = when (source?.node?.string("idname")) {
            "ShaderNodeUVMap" -> source.node.target("storage")?.string("uv_map")
            "ShaderNodeAttribute" -> source.node.target("storage")?.string("name")
            else -> null
        }
        return Color(white, image, uvMap = uvMap.orEmpty(), scale = scale, offset = offset)
    }

    private fun rgb(struct: Struct, r: String, g: String, b: String) = doubleArrayOf(struct.number(r), struct.number(g), struct.number(b))

    private fun srgb(rgb: DoubleArray) = FloatArray(3) { Material.linearToSrgb(rgb[it]).toFloat() }

    companion object {
        private const val MAX_DEPTH = 64
        private const val MAX_GROUP_DEPTH = 16
        private const val DEFAULT_COLOR = 0.8
        private const val DEFAULT_ROUGHNESS = 0.5
        private const val GLASS_OPACITY = 0.3
        private const val FACING_FRESNEL = 0.1
        private const val EMISSIVE_THRESHOLD = 0.75
        private const val DARK = 0.02
        private const val FIRST_TILE = "1001"

        private const val NODE_ACTIVE_OUTPUT = 1 shl 6
        private const val NODE_MUTED = 1 shl 9
        private const val LINK_MUTED = 1 shl 4
        private const val MAPPING_TEXTURE = 1
        private const val RENDER_BLENDED = 1
        private const val BLEND_METHOD_BLEND = 5

        private const val BLEND_MIX = 0
        private const val BLEND_ADD = 1
        private const val BLEND_MULTIPLY = 2
        private const val BLEND_SUBTRACT = 3
        private const val BLEND_SCREEN = 4
        private const val BLEND_DIVIDE = 5
        private const val BLEND_DARKEN = 7
        private const val BLEND_LIGHTEN = 8

        // Types of sockets.
        private const val SOCKET_FLOAT = 0
        private const val SOCKET_VECTOR = 1
        private const val SOCKET_RGBA = 2

        // Settings of the internal renderer.
        private const val MODE_SHADELESS = 1 shl 2
        private const val MODE_VERTEX_COLOR_LIGHT = 1 shl 4
        private const val MODE_Z_TRANSPARENT = 1 shl 6
        private const val MODE_VERTEX_COLOR_PAINT = 1 shl 7
        private const val MODE_TRANSPARENT = 1 shl 16
        private const val MODE_RAY_TRANSPARENT = 1 shl 17
        private const val MAP_TO_COLOR = 1
        private const val MAP_TO_ALPHA = 1 shl 7
        private const val TEXTURE_IMAGE = 8
        private const val TEXTURE_MULTIPLY = 1

        // Sources of images.
        private const val IMAGE_FILE = 1
        private const val IMAGE_SEQUENCE = 2
        private const val IMAGE_TILED = 6

        /** The value of a socket that isn't connected. Before 2.8, these were written without their type. */
        private fun socketValue(socket: Struct): Struct? {
            val block = socket.pointer("default_value") ?: return null
            return block.struct()?.takeIf { it.has("value") } ?: when (socket.int("type")) {
                SOCKET_FLOAT -> block.structAs("bNodeSocketValueFloat")
                SOCKET_VECTOR -> block.structAs("bNodeSocketValueVector")
                SOCKET_RGBA -> block.structAs("bNodeSocketValueRGBA")
                else -> null
            }
        }
    }
}
