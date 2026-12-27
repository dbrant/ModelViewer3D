package com.dmitrybrant.modelviewer.blend

import com.dmitrybrant.modelviewer.blend.BlendFile.Block
import com.dmitrybrant.modelviewer.blend.BlendFile.Struct
import com.dmitrybrant.modelviewer.Material
import java.io.IOException
import kotlin.math.PI

/*
* Reads the meshes of Blender files, which have been stored in several ways:
* - Before 2.63, as triangles and quads (MFace).
* - Since 2.63, as polygons (MPoly) that have ranges of corners (MLoop).
* - Since 3.x, gradually as separate arrays for each attribute, in layers that are identified by
*   their names (such as "position"), instead of by their types.
* - Since 5.0, with those attributes in a different structure (AttributeStorage).
* Files from versions in between may have a mix of these, so each attribute is looked for in all
* of the places where it may be.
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
class BlendMeshReader(private val mesh: Struct, private val groupNames: List<String>) {
    private val version = mesh.file.version
    private val vertexCount = mesh.int("totvert").coerceAtLeast(0)
    private val attributes = readAttributes()

    /** The names of the texture coordinates and colors that are used where none are specified. */
    var defaultUvMap: String? = null
        private set
    var defaultColors: String? = null
        private set

    /** An array of values in a block, each of which has a number of components. A single value may stand for all of them. */
    private class Values(private val block: Block, private val start: Int, private val stride: Int, private val type: String,
                         private val components: Int, val count: Int, private val isSingle: Boolean = false) {
        private val componentSize = when (type) {
            "float", "int" -> 4
            "short", "ushort" -> 2
            else -> 1
        }

        init {
            val last = if (isSingle || count == 0) 0L else (count - 1L) * stride
            if (count > 0 && start + last + componentSize * components > block.bytes.capacity()) {
                throw IOException("Mesh data is truncated.")
            }
        }

        fun number(index: Int, component: Int = 0): Double {
            return BlendFile.readNumber(block.bytes, position(index, component), type)
        }

        fun int(index: Int, component: Int = 0): Int {
            return if (type == "int") block.bytes.getInt(position(index, component)) else number(index, component).toInt()
        }

        fun float(index: Int, component: Int = 0): Float {
            return if (type == "float") block.bytes.getFloat(position(index, component)) else number(index, component).toFloat()
        }

        private fun position(index: Int, component: Int) = start + (if (isSingle) 0 else index * stride) + component * componentSize

        fun floats(count: Int = this.count) = FloatArray(count * components) { float(it / components, it % components) }
    }

    private class Attribute(val name: String, val domain: Int, val type: Int, val values: Values)

    fun read(): PolyMesh? {
        val positions = (attribute("position", DOMAIN_POINT)?.values ?: structValues("mvert", "co", vertexCount)
            ?: layerValues("vdata", LAYER_MVERT, "co", vertexCount))?.floats() ?: return null
        return if (hasPolygons()) readPolygons(positions) else readFaces(positions)
    }

    private fun hasPolygons() = mesh.int("totpoly") > 0

    private fun readPolygons(positions: FloatArray): PolyMesh? {
        val faceCount = mesh.int("totpoly")
        val cornerCount = mesh.int("totloop")
        val faceStarts = IntArray(faceCount + 1)
        val offsets = mesh.pointer("poly_offset_indices")
        val polygons = structBlock("mpoly", "pdata", LAYER_MPOLY)
        // The corners of each face are contiguous, but in old files, faces may be in a different order than their corners.
        var cornerOrder: IntArray? = null
        if (offsets != null) {
            val values = Values(offsets, 0, 4, "int", 1, faceCount + 1)
            for (i in 0..faceCount) {
                faceStarts[i] = values.int(i)
            }
        } else {
            val starts = fieldValues(polygons ?: return null, "loopstart", faceCount) ?: return null
            val sizes = fieldValues(polygons, "totloop", faceCount) ?: return null
            for (i in 0 until faceCount) {
                faceStarts[i + 1] = faceStarts[i] + sizes.int(i)
                if (sizes.int(i) < 0 || starts.int(i) < 0 || starts.int(i).toLong() + sizes.int(i) > cornerCount) {
                    throw IOException("Invalid face in mesh.")
                }
            }
            if ((0 until faceCount).any { starts.int(it) != faceStarts[it] }) {
                val order = IntArray(faceStarts[faceCount])
                for (i in 0 until faceCount) {
                    for (k in 0 until sizes.int(i)) {
                        order[faceStarts[i] + k] = starts.int(i) + k
                    }
                }
                cornerOrder = order
            }
        }
        if (faceStarts[0] != 0 || faceStarts[faceCount] > cornerCount || (0 until faceCount).any { faceStarts[it + 1] < faceStarts[it] }) {
            throw IOException("Invalid face in mesh.")
        }
        fun source(corner: Int) = cornerOrder?.get(corner) ?: corner
        val usedCorners = faceStarts[faceCount]

        val vertexValues = attribute(".corner_vert", DOMAIN_CORNER)?.values
            ?: structBlock("mloop", "ldata", LAYER_MLOOP)?.let { fieldValues(it, "v", cornerCount) } ?: return null
        val cornerVertices = IntArray(usedCorners) { vertexValues.int(source(it)) }
        if (cornerVertices.any { it !in 0 until vertexCount }) {
            throw IOException("Invalid vertex index in mesh.")
        }

        val materials = attribute("material_index", DOMAIN_FACE)?.values ?: polygons?.let { fieldValues(it, "mat_nr", faceCount) }
        // Smooth faces used to be flagged as such, and now flat faces are marked instead.
        val flags = polygons?.let { fieldValues(it, "flag", faceCount) }
        val sharpFaces = attribute("sharp_face", DOMAIN_FACE)?.values
        val smoothFaces = BooleanArray(faceCount) {
            when {
                sharpFaces != null -> sharpFaces.int(it) == 0
                flags != null -> flags.int(it) and FACE_SMOOTH != 0
                else -> true
            }
        }

        val layers = mutableListOf<PolyMesh.Layer>()
        fun addLayer(type: PolyMesh.LayerType, name: String, value: (Int, Int) -> Float) {
            layers.add(PolyMesh.Layer(type, name, FloatArray(usedCorners * type.size) { value(source(it / type.size), it % type.size) }))
        }
        for (attribute in attributes) {
            if (attribute.type == TYPE_FLOAT2 && attribute.domain == DOMAIN_CORNER && !attribute.name.startsWith(".")) {
                addLayer(PolyMesh.LayerType.UV, attribute.name) { corner, k -> attribute.values.float(corner, k) }
            } else if (attribute.type == TYPE_FLOAT_COLOR || attribute.type == TYPE_BYTE_COLOR) {
                // Bytes are sRGB, and floats are linear, as are the colors that materials use.
                val isBytes = attribute.type == TYPE_BYTE_COLOR
                addLayer(PolyMesh.LayerType.COLOR, attribute.name) { corner, k ->
                    val value = attribute.values.float(if (attribute.domain == DOMAIN_CORNER) corner else cornerVertices[corner], k)
                    if (isBytes) value / 255 else if (k < 3) Material.linearToSrgb(value.toDouble()).toFloat() else value
                }
            }
        }
        for (layer in customLayers("ldata")) {
            if (layer.int("type") == LAYER_MLOOPUV) {
                val values = fieldValues(layer.pointer("data") ?: continue, "uv", cornerCount) ?: continue
                addLayer(PolyMesh.LayerType.UV, layer.string("name")) { corner, k -> values.float(corner, k) }
            }
        }
        defaultUvMap = mesh.stringAt("default_uv_map_attribute") ?: activeLayerName("ldata", setOf(LAYER_FLOAT2, LAYER_MLOOPUV))
        defaultColors = mesh.stringAt("default_color_attribute") ?: activeLayerName("ldata", setOf(LAYER_BYTE_COLOR, LAYER_COLOR))
        return finish(PolyMesh(positions, faceStarts, cornerVertices, IntArray(faceCount) { materials?.int(it) ?: 0 }, smoothFaces, layers))
    }

    private fun readFaces(positions: FloatArray): PolyMesh? {
        val totalFaces = mesh.int("totface")
        val faces = structBlock("mface", "fdata", LAYER_MFACE) ?: return null
        val vertices = Array(4) { fieldValues(faces, "v${it + 1}", totalFaces) ?: return null }
        val materials = fieldValues(faces, "mat_nr", totalFaces) ?: return null
        val flags = fieldValues(faces, "flag", totalFaces) ?: return null
        // In very old files, faces with only two vertices are edges.
        val used = (0 until totalFaces).filter { vertices[2].int(it) != 0 }
        val faceStarts = IntArray(used.size + 1)
        for (i in used.indices) {
            // The fourth vertex is 0 for triangles (and the vertices of quads are ordered such that it isn't).
            faceStarts[i + 1] = faceStarts[i] + if (vertices[3].int(used[i]) != 0) 4 else 3
        }
        val cornerFaces = IntArray(faceStarts[used.size])
        for (i in used.indices) {
            cornerFaces.fill(i, faceStarts[i], faceStarts[i + 1])
        }
        val cornerVertices = IntArray(cornerFaces.size) { vertices[it - faceStarts[cornerFaces[it]]].int(used[cornerFaces[it]]) }
        if (cornerVertices.any { it !in 0 until vertexCount }) {
            throw IOException("Invalid vertex index in mesh.")
        }

        val layers = mutableListOf<PolyMesh.Layer>()
        fun addUvLayer(name: String, block: Block) {
            val field = block.type?.fields?.get("uv") ?: return
            val stride = block.type?.size ?: return
            val values = Values(block, field.offset, stride, "float", field.length, totalFaces)
            layers.add(PolyMesh.Layer(PolyMesh.LayerType.UV, name, FloatArray(cornerFaces.size * 2) {
                val face = cornerFaces[it / 2]
                values.float(used[face], (it / 2 - faceStarts[face]) * 2 + it % 2)
            }))
        }
        fun addColorLayer(name: String, block: Block) {
            // Every face has four colors of four bytes: alpha, and then blue, green, and red (although their names are the other way around).
            val values = Values(block, 0, 4, "uchar", 4, totalFaces * 4)
            layers.add(PolyMesh.Layer(PolyMesh.LayerType.COLOR, name, FloatArray(cornerFaces.size * 4) {
                val face = cornerFaces[it / 4]
                values.float(used[face] * 4 + it / 4 - faceStarts[face], 3 - it % 4) / 255
            }))
        }
        for (layer in customLayers("fdata")) {
            val data = layer.pointer("data") ?: continue
            when (layer.int("type")) {
                LAYER_MTFACE -> addUvLayer(layer.string("name"), data)
                LAYER_MCOL -> addColorLayer(layer.string("name"), data)
            }
        }
        defaultUvMap = activeLayerName("fdata", setOf(LAYER_MTFACE))
        defaultColors = activeLayerName("fdata", setOf(LAYER_MCOL))
        if (layers.none { it.type == PolyMesh.LayerType.UV }) {
            (mesh.pointer("mtface") ?: mesh.pointer("tface"))?.let { addUvLayer("", it) }
        }
        if (layers.none { it.type == PolyMesh.LayerType.COLOR }) {
            mesh.pointer("mcol")?.let { addColorLayer("", it) }
        }
        return finish(PolyMesh(positions, faceStarts, cornerVertices, IntArray(used.size) { materials.int(used[it]) },
            BooleanArray(used.size) { flags.int(used[it]) and FACE_SMOOTH != 0 }, layers))
    }

    /** Adds what's common to all kinds of meshes: the properties of edges, and the weights of vertices. */
    private fun finish(mesh: PolyMesh): PolyMesh {
        val creases = HashMap<Long, Float>()
        val sharpEdges = HashSet<Long>()
        val edgeCount = this.mesh.int("totedge")
        val edgeBlock = structBlock("medge", "edata", LAYER_MEDGE)
        val edgeAttribute = attribute(".edge_verts", DOMAIN_EDGE)?.values
        val v1 = edgeAttribute ?: edgeBlock?.let { fieldValues(it, "v1", edgeCount) }
        val v2 = edgeBlock?.let { fieldValues(it, "v2", edgeCount) }
        if (v1 != null && (edgeAttribute != null || v2 != null)) {
            val creaseValues = attribute("crease_edge", DOMAIN_EDGE)?.values ?: layerValues("edata", LAYER_CREASE, null, edgeCount)
            val creaseBytes = if (creaseValues == null) edgeBlock?.let { fieldValues(it, "crease", edgeCount) } else null
            val sharpValues = attribute("sharp_edge", DOMAIN_EDGE)?.values
            val flags = if (sharpValues == null) edgeBlock?.let { fieldValues(it, "flag", edgeCount) } else null
            for (i in 0 until edgeCount) {
                val crease = creaseValues?.float(i) ?: creaseBytes?.let { (it.int(i) and 0xff) / 255f } ?: 0f
                val isSharp = if (sharpValues != null) sharpValues.int(i) != 0 else flags != null && flags.int(i) and EDGE_SHARP != 0
                if (crease > 0 || isSharp) {
                    val key = PolyMesh.edgeKey(v1.int(i), if (edgeAttribute != null) edgeAttribute.int(i, 1) else v2!!.int(i))
                    if (crease > 0) creases[key] = crease
                    if (isSharp) sharpEdges.add(key)
                }
            }
        }

        // Before 4.1, faces were only split at sharp edges if that was enabled for the mesh, along with an angle.
        var splitsSharpEdges = true
        var splitAngle = PolyMesh.NO_SPLIT_ANGLE
        if (version < 401) {
            splitsSharpEdges = this.mesh.int("flag") and MESH_AUTO_SMOOTH != 0
            if (splitsSharpEdges) {
                val angle = this.mesh.number("smoothresh")
                // It used to be an integer, in degrees.
                val isDegrees = this.mesh.type.fields["smoothresh"]?.type == "short"
                splitAngle = (if (isDegrees) angle * PI / 180 else angle).toFloat()
            }
        }
        return PolyMesh(mesh.positions, mesh.faceStarts, mesh.cornerVertices, mesh.faceMaterials, mesh.smoothFaces, mesh.layers,
            readWeights(), creases, sharpEdges, splitsSharpEdges, splitAngle)
    }

    private fun readWeights(): PolyMesh.VertexWeights? {
        val block = structBlock("dvert", "vdata", LAYER_MDEFORMVERT) ?: return null
        if (block.count < vertexCount || block.type?.name != "MDeformVert") {
            return null
        }
        val lists = Array(vertexCount) { block.struct(it)?.pointer("dw") }
        val counts = IntArray(vertexCount) { lists[it]?.let { list -> minOf(block.struct(it)?.int("totweight") ?: 0, list.count).coerceAtLeast(0) } ?: 0 }
        val starts = IntArray(vertexCount + 1)
        for (v in 0 until vertexCount) {
            starts[v + 1] = starts[v] + counts[v]
        }
        val groups = IntArray(starts[vertexCount])
        val weights = FloatArray(groups.size)
        for (v in 0 until vertexCount) {
            for (i in 0 until counts[v]) {
                val weight = lists[v]?.struct(i) ?: continue
                groups[starts[v] + i] = weight.int("def_nr")
                weights[starts[v] + i] = weight.number("weight").toFloat()
            }
        }
        return PolyMesh.VertexWeights(starts, groups, weights, groupNames)
    }

    private fun attribute(name: String, domain: Int) = attributes.firstOrNull { it.name == name && it.domain == domain }

    /** Reads the attributes that have names, from wherever this version stores them. */
    private fun readAttributes(): List<Attribute> {
        val result = mutableListOf<Attribute>()
        val sizes = intArrayOf(vertexCount, mesh.int("totedge"), mesh.int("totpoly"), mesh.int("totloop"))
        // Version 5: each attribute points to a struct, which points to the data.
        val storage = mesh.struct("attribute_storage")
        val list = storage?.pointer("dna_attributes")
        if (list != null) {
            for (i in 0 until storage.int("dna_attributes_num")) {
                val attribute = list.struct(i) ?: break
                val domain = attribute.int("domain")
                val (type, components) = ATTRIBUTE_TYPES[attribute.int("data_type")] ?: continue
                val array = attribute.target("data") ?: continue
                val data = array.pointer("data") ?: continue
                val isSingle = attribute.int("storage_type") == STORAGE_SINGLE || array.int("is_single") != 0
                val count = sizes.getOrNull(domain) ?: continue
                result.add(Attribute(attribute.stringAt("name") ?: continue, domain, attribute.int("data_type"),
                    Values(data, 0, components * (if (type == "float" || type == "int") 4 else 1), type, components, count, isSingle)))
            }
        }
        // Earlier versions: attributes are layers, with names since 2.9x (although not all of those were in use until later).
        for ((domain, name) in listOf("vdata", "edata", "pdata", "ldata").withIndex()) {
            for (layer in customLayers(name)) {
                val attributeType = LAYER_ATTRIBUTE_TYPES[layer.int("type")] ?: continue
                val (type, components) = ATTRIBUTE_TYPES[attributeType] ?: continue
                val data = layer.pointer("data") ?: continue
                result.add(Attribute(layer.string("name"), domain, attributeType,
                    Values(data, 0, components * (if (type == "float" || type == "int") 4 else 1), type, components, sizes[domain])))
            }
        }
        return result
    }

    private fun customLayers(name: String): List<Struct> {
        val data = mesh.struct(name) ?: return emptyList()
        val layers = data.pointer("layers") ?: return emptyList()
        return (0 until minOf(data.int("totlayer"), layers.count)).mapNotNull { layers.struct(it) }
    }

    /** The name of the layer that's used for rendering, among those with the given types. */
    private fun activeLayerName(data: String, types: Set<Int>): String? {
        for (type in types) {
            val layers = customLayers(data).filter { it.int("type") == type }
            if (layers.isNotEmpty()) {
                return (layers.getOrNull(layers[0].int("active_rnd")) ?: layers[0]).string("name")
            }
        }
        return null
    }

    /** The array of structs that a field of the mesh points to, or a layer that has it instead. */
    private fun structBlock(field: String, data: String, layerType: Int): Block? {
        return (mesh.pointer(field) ?: customLayers(data).firstOrNull { it.int("type") == layerType }?.pointer("data"))?.takeIf { it.type != null }
    }

    private fun structValues(pointer: String, field: String, count: Int) = mesh.pointer(pointer)?.let { fieldValues(it, field, count) }

    /** The values of a layer: those of a field if the layer consists of structs, or else plain floats. */
    private fun layerValues(data: String, layerType: Int, field: String?, count: Int): Values? {
        val block = customLayers(data).firstOrNull { it.int("type") == layerType }?.pointer("data") ?: return null
        return if (field != null) fieldValues(block, field, count) else Values(block, 0, 4, "float", 1, count)
    }

    /** The values of a field of each struct in a block. */
    private fun fieldValues(block: Block, name: String, count: Int): Values? {
        val type = block.type ?: return null
        val field = type.fields[name] ?: return null
        return Values(block, field.offset, type.size, field.type, field.length, count)
    }

    companion object {
        private const val FACE_SMOOTH = 1
        private const val EDGE_SHARP = 1 shl 9
        private const val MESH_AUTO_SMOOTH = 1 shl 5

        // Types of layers (eCustomDataType).
        private const val LAYER_MVERT = 0
        private const val LAYER_MDEFORMVERT = 2
        private const val LAYER_MEDGE = 3
        private const val LAYER_MFACE = 4
        private const val LAYER_MTFACE = 5
        private const val LAYER_MCOL = 6
        private const val LAYER_MLOOPUV = 16
        private const val LAYER_BYTE_COLOR = 17
        private const val LAYER_MPOLY = 25
        private const val LAYER_MLOOP = 26
        private const val LAYER_CREASE = 30
        private const val LAYER_COLOR = 47
        private const val LAYER_FLOAT2 = 49

        // Where attributes are stored (AttrDomain).
        private const val DOMAIN_POINT = 0
        private const val DOMAIN_EDGE = 1
        private const val DOMAIN_FACE = 2
        private const val DOMAIN_CORNER = 3

        private const val STORAGE_SINGLE = 1

        // Types of attributes (AttrType).
        private const val TYPE_FLOAT2 = 6
        private const val TYPE_BYTE_COLOR = 9
        private const val TYPE_FLOAT_COLOR = 10

        /** The type and number of components of the types of attributes that are used here. */
        private val ATTRIBUTE_TYPES = mapOf(0 to Pair("bool", 1), 1 to Pair("int8_t", 1), 3 to Pair("int", 1), 4 to Pair("int", 2),
            5 to Pair("float", 1), TYPE_FLOAT2 to Pair("float", 2), 7 to Pair("float", 3),
            TYPE_BYTE_COLOR to Pair("uchar", 4), TYPE_FLOAT_COLOR to Pair("float", 4))

        /** The types of attributes that correspond to types of layers. */
        private val LAYER_ATTRIBUTE_TYPES = mapOf(10 to 5, 11 to 3, LAYER_BYTE_COLOR to TYPE_BYTE_COLOR, 45 to 1, 46 to 4,
            LAYER_COLOR to TYPE_FLOAT_COLOR, 48 to 7, LAYER_FLOAT2 to TYPE_FLOAT2, 50 to 0)
    }
}
