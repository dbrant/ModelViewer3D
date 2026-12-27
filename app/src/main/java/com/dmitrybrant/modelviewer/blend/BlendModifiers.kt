package com.dmitrybrant.modelviewer.blend

import com.dmitrybrant.modelviewer.blend.BlendFile.Struct
import com.dmitrybrant.modelviewer.util.FloatList
import com.dmitrybrant.modelviewer.util.IntList
import com.dmitrybrant.modelviewer.util.Transforms
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sqrt

/*
* Applies what changes the mesh of an object before it's shown: its shape keys, and its modifiers
* (of which files have only the settings, and not the results). The modifiers that are supported
* are Mirror, Subdivision Surface, Solidify, Array, Armature, Edge Split, and Smooth by Angle.
* Others are ignored.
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
class BlendModifiers(
    private val obj: Struct,
    /** Gives the transform of an object to world coordinates. */
    private val worldTransform: (Struct) -> DoubleArray,
    private val maxSubdivisions: Int
) {
    private val version = obj.file.version

    fun apply(source: PolyMesh): PolyMesh {
        var mesh = applyShapeKeys(source)
        // An object may be deformed by an armature that's its parent, without having a modifier for it.
        if (obj.int("partype") and PARENT_TYPE_MASK == PARENT_ARMATURE) {
            obj.target("parent")?.let { mesh = deform(mesh, it, preservesVolume = false) }
        }
        // Subdivided meshes have no vertex weights, so armatures are applied before subdividing, which gives nearly the same shape.
        val modifiers = obj.list("modifiers").filter { it.struct("modifier").let { m -> m != null && m.int("mode") and MODE_RENDER != 0 } }
        val firstSubdivision = modifiers.indexOfFirst { it.type.name == "SubsurfModifierData" }
        val ordered = if (firstSubdivision < 0) modifiers else {
            val (armatures, others) = modifiers.drop(firstSubdivision).partition { it.type.name == "ArmatureModifierData" }
            modifiers.take(firstSubdivision) + armatures + others
        }
        for (block in ordered) {
            mesh = when (block.type.name) {
                "MirrorModifierData" -> mirror(mesh, block)
                "SubsurfModifierData" -> subdivide(mesh, block)
                "SolidifyModifierData" -> solidify(mesh, block)
                "ArrayModifierData" -> array(mesh, block)
                "ArmatureModifierData" -> {
                    val armature = block.target("object")
                    val flags = block.int("deformflag")
                    if (armature != null && flags and DEFORM_VERTEX_GROUPS != 0) deform(mesh, armature, flags and DEFORM_PRESERVE_VOLUME != 0) else mesh
                }
                "EdgeSplitModifierData" -> edgeSplit(mesh, block)
                "NodesModifierData" -> smoothByAngle(mesh, block)
                else -> mesh
            }
        }
        return mesh
    }

    private fun applyShapeKeys(mesh: PolyMesh): PolyMesh {
        val key = obj.target("data")?.target("key") ?: return mesh
        val blocks = key.list("block")
        if (blocks.size < 2 || key.int("type") != SHAPE_KEYS_RELATIVE) {
            return mesh
        }
        fun shape(block: Struct): FloatArray? {
            val bytes = block.pointer("data")?.bytes ?: return null
            // The shapes may be out of date, if the mesh was edited.
            if (block.int("totelem") != mesh.vertexCount || bytes.capacity() < mesh.positions.size * 4) {
                return null
            }
            return FloatArray(mesh.positions.size) { bytes.getFloat(it * 4) }
        }
        val positions = shape(blocks[0]) ?: return mesh
        for (i in 1 until blocks.size) {
            val block = blocks[i]
            val value = block.number("curval").toFloat()
            if (value == 0f || block.int("flag") and SHAPE_KEY_MUTED != 0) {
                continue
            }
            val shape = shape(block) ?: continue
            val base = blocks.getOrNull(block.int("relative"))?.let { shape(it) } ?: continue
            val influence = vertexGroupWeights(mesh, block.string("vgroup"))
            for (k in positions.indices) {
                positions[k] += (shape[k] - base[k]) * value * (influence?.get(k / 3) ?: 1f)
            }
        }
        return mesh.copy(positions = positions)
    }

    /** The weight of each vertex in a group, or null if there's no such group. */
    private fun vertexGroupWeights(mesh: PolyMesh, name: String): FloatArray? {
        val weights = mesh.weights ?: return null
        val group = weights.groupNames.indexOf(name)
        if (name.isEmpty() || group < 0) {
            return null
        }
        return FloatArray(mesh.vertexCount) { v ->
            (weights.starts[v] until weights.starts[v + 1]).firstOrNull { weights.groups[it] == group }?.let { weights.weights[it] } ?: 0f
        }
    }

    private fun mirror(source: PolyMesh, modifier: Struct): PolyMesh {
        val flags = modifier.int("flag")
        // Before 2.5, there was only one axis.
        val axes = (0 until 3).filter { flags and (MIRROR_AXIS_X shl it) != 0 }.ifEmpty { listOf(modifier.int("axis").coerceIn(0, 2)) }
        val tolerance = if (flags and MIRROR_NO_MERGE != 0) -1.0 else modifier.number("tolerance")
        // The mirror may be at another object.
        val toMirror = modifier.target("mirror_ob")?.let { mirrorObject ->
            Transforms.inverse(worldTransform(mirrorObject))?.let { Transforms.multiply(it, worldTransform(obj)) }
        }
        val fromMirror = toMirror?.let { Transforms.inverse(it) }
        var mesh = source
        for (axis in axes) {
            var transform = Transforms.scaling(DoubleArray(3) { if (it == axis) -1.0 else 1.0 })
            if (toMirror != null && fromMirror != null) {
                transform = Transforms.multiply(fromMirror, Transforms.multiply(transform, toMirror))
            }
            val n = mesh.vertexCount
            val positions = mesh.positions.copyOf(n * 6)
            // Vertices that are close to the mirror are merged with their own reflections.
            val map = IntArray(n) { it + n }
            val point = DoubleArray(3)
            for (v in 0 until n) {
                val i = v * 3
                Transforms.transformPoint(transform, 0, positions[i].toDouble(), positions[i + 1].toDouble(), positions[i + 2].toDouble(), point, 0)
                val dx = point[0] - positions[i]
                val dy = point[1] - positions[i + 1]
                val dz = point[2] - positions[i + 2]
                val merges = sqrt(dx * dx + dy * dy + dz * dz) <= tolerance
                if (merges) {
                    map[v] = v
                }
                for (k in 0 until 3) {
                    if (merges) {
                        positions[i + k] = ((positions[i + k] + point[k]) / 2).toFloat()
                    }
                    positions[(n + v) * 3 + k] = if (merges) positions[i + k] else point[k].toFloat()
                }
            }
            // The groups of bones on one side become those of the other side.
            val weights = mesh.weights?.let { weights ->
                val flipped = if (flags and MIRROR_VERTEX_GROUPS != 0) {
                    IntArray(weights.groupNames.size) { group ->
                        weights.groupNames.indexOf(flipSide(weights.groupNames[group])).let { if (it < 0) group else it }
                    }
                } else null
                weights.select(IntArray(n * 2) { it % n }) { v, group -> if (v < n) group else flipped?.getOrNull(group) ?: group }
            }
            mesh = assemble(mesh, positions, weights, listOf(
                Part(IntArray(n) { it }),
                Part(map, isReversed = true, skipsMerged = true, flipU = flags and MIRROR_U != 0, flipV = flags and MIRROR_V != 0)))
        }
        return mesh
    }

    private fun subdivide(mesh: PolyMesh, modifier: Struct): PolyMesh {
        var levels = modifier.int("renderLevels").coerceIn(0, maxSubdivisions)
        // Every level has four times as many faces, except for the first, which has one for each corner.
        while (levels > 0 && mesh.cornerCount.toLong() shl (2 * (levels - 1)) > MAX_SUBDIVIDED_FACES) {
            levels--
        }
        val flags = modifier.int("flags")
        return Subdivision.subdivide(mesh, levels,
            isSmooth = modifier.int("subdivType") == SUBDIVISION_CATMULL_CLARK,
            // Creases can only be disabled since 2.8.
            usesCreases = version < 280 || flags and SUBDIVISION_USE_CREASES != 0,
            keepsCorners = modifier.int("boundary_smooth") == SUBDIVISION_KEEP_CORNERS)
    }

    private fun solidify(mesh: PolyMesh, modifier: Struct): PolyMesh {
        val flags = modifier.int("flag")
        val thickness = modifier.number("offset")
        // One side is moved along the normals, and the other one against them, depending on the offset (from -1 to 1).
        val innerOffset = (modifier.number("offset_fac") - 1) / 2 * thickness
        val outerOffset = thickness + innerOffset
        val n = mesh.vertexCount
        val faceNormals = mesh.faceNormals()
        val normals = mesh.vertexNormals(faceNormals)
        val scales = if (flags and SOLIDIFY_EVEN != 0) evenThicknessScales(mesh, faceNormals, normals) else null
        val influence = vertexGroupWeights(mesh, modifier.string("defgrp_name"))
        val inverted = flags and SOLIDIFY_INVERT_GROUP != 0
        val positions = FloatArray(n * 6) {
            val v = (it / 3) % n
            var offset = if (it < n * 3) outerOffset else innerOffset
            offset *= scales?.get(v)?.toDouble() ?: 1.0
            influence?.let { weights -> offset *= if (inverted) 1 - weights[v] else weights[v] }
            (mesh.positions[v * 3 + it % 3] + normals[v * 3 + it % 3] * offset).toFloat()
        }

        val isFlipped = flags and SOLIDIFY_FLIP != 0
        val parts = mutableListOf<Part>()
        if (flags and SOLIDIFY_ONLY_RIM == 0) {
            parts.add(Part(IntArray(n) { it }, isReversed = isFlipped))
            parts.add(Part(IntArray(n) { it + n }, isReversed = !isFlipped, materialOffset = modifier.int("mat_ofs")))
        } else {
            parts.add(Part(IntArray(n) { it }, isReversed = isFlipped))
        }
        val rim = mutableListOf<ExtraFace>()
        if (flags and SOLIDIFY_RIM != 0) {
            val edges = EdgeTable(mesh)
            for (face in 0 until mesh.faceCount) {
                for (corner in mesh.faceStarts[face] until mesh.faceStarts[face + 1]) {
                    if (edges.faceCounts[edges.cornerEdges[corner]] != 1) {
                        continue
                    }
                    val next = mesh.nextCorner(face, corner)
                    val a = mesh.cornerVertices[corner]
                    val b = mesh.cornerVertices[next]
                    val vertices = intArrayOf(b, a, a + n, b + n)
                    val corners = intArrayOf(next, corner, corner, next)
                    if (isFlipped) {
                        vertices.reverse()
                        corners.reverse()
                    }
                    rim.add(ExtraFace(vertices, corners, face, modifier.int("mat_ofs_rim")))
                }
            }
        }
        return assemble(mesh, positions, mesh.weights?.select(IntArray(n * 2) { it % n }), parts, rim)
    }

    /** How much further each vertex has to move for the faces around it to move by the same distance. */
    private fun evenThicknessScales(mesh: PolyMesh, faceNormals: FloatArray, normals: FloatArray): FloatArray {
        val sums = FloatArray(mesh.vertexCount)
        val counts = IntArray(mesh.vertexCount)
        for (face in 0 until mesh.faceCount) {
            for (corner in mesh.faceStarts[face] until mesh.faceStarts[face + 1]) {
                val v = mesh.cornerVertices[corner]
                val dot = abs((0 until 3).sumOf { (faceNormals[face * 3 + it] * normals[v * 3 + it]).toDouble() })
                sums[v] += (1 / dot.coerceAtLeast(MIN_EVEN_THICKNESS_COS)).toFloat()
                counts[v]++
            }
        }
        return FloatArray(sums.size) { if (counts[it] > 0) sums[it] / counts[it] else 1f }
    }

    private fun array(mesh: PolyMesh, modifier: Struct): PolyMesh {
        val offsetType = modifier.int("offset_type")
        val offset = DoubleArray(3)
        if (offsetType and ARRAY_OFFSET_CONSTANT != 0) {
            val constant = modifier.vector("offset")
            for (k in 0 until 3) offset[k] += constant[k]
        }
        if (offsetType and ARRAY_OFFSET_RELATIVE != 0 && mesh.vertexCount > 0) {
            val relative = modifier.vector("scale")
            for (k in 0 until 3) {
                var min = Float.MAX_VALUE
                var max = -Float.MAX_VALUE
                for (i in k until mesh.positions.size step 3) {
                    min = minOf(min, mesh.positions[i])
                    max = maxOf(max, mesh.positions[i])
                }
                offset[k] += relative[k] * (max - min)
            }
        }
        var step = Transforms.translation(offset)
        if (offsetType and ARRAY_OFFSET_OBJECT != 0) {
            modifier.target("offset_ob")?.let { offsetObject ->
                Transforms.inverse(worldTransform(obj))?.let {
                    step = Transforms.multiply(step, Transforms.multiply(it, worldTransform(offsetObject)))
                }
            }
        }
        val distance = sqrt(step[12] * step[12] + step[13] * step[13] + step[14] * step[14])
        var count = modifier.int("count")
        if (modifier.int("fit_type") == ARRAY_FIT_LENGTH) {
            count = if (distance > 1e-6) ((modifier.number("length") + 1e-6) / distance).coerceAtMost(1e6).toInt() + 1 else 1
        }
        count = count.coerceIn(1, maxOf(MAX_ARRAY_CORNERS / maxOf(mesh.cornerCount, 1), 1))
        if (count == 1) {
            return mesh
        }

        val n = mesh.vertexCount
        val positions = mesh.positions.copyOf(n * 3 * count)
        val point = DoubleArray(3)
        var transform = step
        for (i in 1 until count) {
            for (v in 0 until n) {
                Transforms.transformPoint(transform, 0, positions[v * 3].toDouble(), positions[v * 3 + 1].toDouble(), positions[v * 3 + 2].toDouble(), point, 0)
                for (k in 0 until 3) {
                    positions[(i * n + v) * 3 + k] = point[k].toFloat()
                }
            }
            transform = Transforms.multiply(transform, step)
        }
        return assemble(mesh, positions, mesh.weights?.select(IntArray(n * count) { it % n }), List(count) { i -> Part(IntArray(n) { it + i * n }) })
    }

    /** Poses the mesh by the bones of an armature, each of which moves the vertices of the group that has its name. */
    private fun deform(mesh: PolyMesh, armatureObject: Struct, preservesVolume: Boolean): PolyMesh {
        val weights = mesh.weights ?: return mesh
        val armature = armatureObject.target("data") ?: return mesh
        if (armature.int("flag") and ARMATURE_REST_POSITION != 0) {
            return mesh
        }
        val bones = HashMap<String, Struct>()
        fun addBones(list: List<Struct>) {
            for (bone in list) {
                if (bones.put(bone.string("name"), bone) == null) {
                    addBones(bone.list("childbase"))
                }
            }
        }
        addBones(armature.list("bonebase"))
        val channels = armatureObject.target("pose")?.list("chanbase").orEmpty().associateBy { it.string("name") }

        val toArmature = Transforms.inverse(worldTransform(armatureObject))?.let { Transforms.multiply(it, worldTransform(obj)) } ?: return mesh
        val fromArmature = Transforms.inverse(toArmature) ?: return mesh
        val blend = if (preservesVolume) DualQuaternionBlend() else LinearBlend()
        // Bones move vertices from where they are at rest to where they're posed.
        val transforms = weights.groupNames.map { name ->
            val bone = bones[name]?.takeIf { it.int("flag") and BONE_NO_DEFORM == 0 }
            val pose = channels[name]?.matrix("pose_mat")
            val rest = bone?.matrix("arm_mat")?.let { Transforms.inverse(it) }
            if (pose != null && rest != null) {
                blend.prepare(Transforms.multiply(pose, rest))
            } else null
        }
        val positions = mesh.positions.copyOf()
        val point = DoubleArray(3)
        for (v in 0 until mesh.vertexCount) {
            blend.clear()
            for (i in weights.starts[v] until weights.starts[v + 1]) {
                val transform = transforms.getOrNull(weights.groups[i]) ?: continue
                blend.add(transform, weights.weights[i].toDouble())
            }
            if (blend.totalWeight > MIN_TOTAL_WEIGHT) {
                Transforms.transformPoint(toArmature, 0, mesh.positions[v * 3].toDouble(), mesh.positions[v * 3 + 1].toDouble(),
                    mesh.positions[v * 3 + 2].toDouble(), point, 0)
                blend.transform(point)
                Transforms.transformPoint(fromArmature, 0, point[0], point[1], point[2], point, 0)
                for (k in 0 until 3) {
                    positions[v * 3 + k] = point[k].toFloat()
                }
            }
        }
        return mesh.copy(positions = positions)
    }

    /** Combines the transforms of the bones that move a vertex. */
    private abstract class Blend {
        var totalWeight = 0.0
            protected set
        protected abstract val sum: DoubleArray

        /** Converts a transform to the values that are blended. */
        abstract fun prepare(transform: DoubleArray): DoubleArray

        abstract fun transform(point: DoubleArray)

        open fun add(values: DoubleArray, weight: Double) {
            for (k in sum.indices) {
                sum[k] += values[k] * weight
            }
            totalWeight += weight
        }

        fun clear() {
            sum.fill(0.0)
            totalWeight = 0.0
        }
    }

    private class LinearBlend : Blend() {
        override val sum = DoubleArray(16)

        override fun prepare(transform: DoubleArray) = transform

        override fun transform(point: DoubleArray) {
            Transforms.transformPoint(sum, 0, point[0], point[1], point[2], point, 0)
            for (k in 0 until 3) {
                point[k] /= totalWeight
            }
        }
    }

    /**
     * Blends rotations as dual quaternions, which keeps joints from collapsing when they're bent or twisted.
     * The values are the rotation (w, x, y, z), the dual part (which has the translation), and then the
     * matrix of any scaling, which is applied before them.
     */
    private class DualQuaternionBlend : Blend() {
        override val sum = DoubleArray(24)
        private val rotation = DoubleArray(4)

        override fun prepare(transform: DoubleArray): DoubleArray {
            val rigid = withoutScale(transform)
            val q = Transforms.toQuaternion(rigid)
            val x = rigid[12]
            val y = rigid[13]
            val z = rigid[14]
            val values = DoubleArray(24)
            q.copyInto(values)
            values[4] = -0.5 * (x * q[1] + y * q[2] + z * q[3])
            values[5] = 0.5 * (x * q[0] + y * q[3] - z * q[2])
            values[6] = 0.5 * (-x * q[3] + y * q[0] + z * q[1])
            values[7] = 0.5 * (x * q[2] - y * q[1] + z * q[0])
            (Transforms.inverse(rigid)?.let { Transforms.multiply(it, transform) } ?: Transforms.identity()).copyInto(values, 8)
            return values
        }

        override fun add(values: DoubleArray, weight: Double) {
            // A quaternion and its negative are the same rotation, so use whichever is closer to the others.
            val sign = if ((0 until 4).sumOf { values[it] * sum[it] } < 0) -1 else 1
            for (k in sum.indices) {
                sum[k] += values[k] * weight * (if (k < 8) sign else 1)
            }
            totalWeight += weight
        }

        override fun transform(point: DoubleArray) {
            Transforms.transformPoint(sum, 8, point[0], point[1], point[2], point, 0)
            val length = sqrt((0 until 4).sumOf { sum[it] * sum[it] })
            if (length < MIN_TOTAL_WEIGHT) {
                return
            }
            for (k in 0 until 4) {
                rotation[k] = sum[k] / length
            }
            val (w, x, y, z) = rotation
            val dw = sum[4] / length
            val dx = sum[5] / length
            val dy = sum[6] / length
            val dz = sum[7] / length
            val px = point[0] / totalWeight
            val py = point[1] / totalWeight
            val pz = point[2] / totalWeight
            // v + 2 * cross(r, cross(r, v) + w * v)
            val cx = y * pz - z * py + w * px
            val cy = z * px - x * pz + w * py
            val cz = x * py - y * px + w * pz
            point[0] = px + 2 * (y * cz - z * cy) + 2 * (w * dx - dw * x + y * dz - z * dy)
            point[1] = py + 2 * (z * cx - x * cz) + 2 * (w * dy - dw * y + z * dx - x * dz)
            point[2] = pz + 2 * (x * cy - y * cx) + 2 * (w * dz - dw * z + x * dy - y * dx)
        }

        /** The rotation and translation of a transform, by making its axes perpendicular. */
        private fun withoutScale(m: DoubleArray): DoubleArray {
            val result = m.copyOf()
            for (axis in 0 until 3) {
                for (other in 0 until axis) {
                    val dot = (0 until 3).sumOf { result[axis * 4 + it] * result[other * 4 + it] }
                    for (k in 0 until 3) {
                        result[axis * 4 + k] -= result[other * 4 + k] * dot
                    }
                }
                val length = sqrt((0 until 3).sumOf { result[axis * 4 + it] * result[axis * 4 + it] })
                if (length < 1e-9) {
                    return Transforms.translation(doubleArrayOf(m[12], m[13], m[14]))
                }
                for (k in 0 until 3) {
                    result[axis * 4 + k] /= length
                }
            }
            // A reflection isn't a rotation, so it's left as part of the scale.
            if (Transforms.determinant(result) < 0) {
                for (k in 0 until 12) {
                    result[k] = -result[k]
                }
            }
            return result
        }
    }

    private fun edgeSplit(mesh: PolyMesh, modifier: Struct): PolyMesh {
        val flags = modifier.int("flags")
        // The angle used to be in degrees.
        val angle = modifier.number("split_angle").let { if (it > PI) it * PI / 180 else it }.toFloat()
        return mesh.copy(splitsSharpEdges = mesh.splitsSharpEdges || flags and EDGE_SPLIT_SHARP != 0,
            splitAngle = if (flags and EDGE_SPLIT_ANGLE != 0) minOf(mesh.splitAngle, angle) else mesh.splitAngle)
    }

    /** Since 4.1, smoothing by angle is done by a node group that comes with Blender. */
    private fun smoothByAngle(mesh: PolyMesh, modifier: Struct): PolyMesh {
        val name = modifier.target("node_group")?.idName ?: return mesh
        if (!name.startsWith("Smooth by Angle") && !name.startsWith("Auto Smooth")) {
            return mesh
        }
        // The angle is the only number among its inputs.
        val angle = modifier.struct("settings")?.target("properties")?.struct("data")?.list("group").orEmpty()
            .firstOrNull { it.int("type") == PROPERTY_FLOAT }?.struct("data")?.let { data ->
                data.type.fields["val"]?.let { data.block.bytes.getFloat(data.offset + it.offset) }
            }?.takeIf { it > 0 } ?: DEFAULT_SMOOTH_ANGLE
        return mesh.copy(splitAngle = minOf(mesh.splitAngle, angle))
    }

    /** A copy of the faces of a mesh, with other vertices. */
    private class Part(val vertexMap: IntArray, val isReversed: Boolean = false, val materialOffset: Int = 0,
                       val flipU: Boolean = false, val flipV: Boolean = false,
                       /** Whether to leave out faces that would have the same vertices as the original ones. */
                       val skipsMerged: Boolean = false)

    /** A new face, whose attributes are those of some of the corners of an existing one. */
    private class ExtraFace(val vertices: IntArray, val sourceCorners: IntArray, val sourceFace: Int, val materialOffset: Int)

    /** Makes a mesh from several copies of a mesh, and any other faces. */
    private fun assemble(source: PolyMesh, positions: FloatArray, weights: PolyMesh.VertexWeights?, parts: List<Part>,
                         extraFaces: List<ExtraFace> = emptyList()): PolyMesh {
        val faceStarts = IntList(parts.size * source.faceCount + extraFaces.size + 1)
        val cornerVertices = IntList(parts.size * source.cornerCount + extraFaces.size * 4)
        val materials = IntList(faceStarts.array.size)
        val smoothFaces = BooleanArray(parts.size * source.faceCount + extraFaces.size)
        val layerValues = source.layers.map { FloatList(cornerVertices.array.size * it.type.size) }
        fun copyCorner(corner: Int, part: Part?) {
            for ((i, layer) in source.layers.withIndex()) {
                for (k in 0 until layer.type.size) {
                    val value = layer.values[corner * layer.type.size + k]
                    val isFlipped = part != null && layer.type == PolyMesh.LayerType.UV && (if (k == 0) part.flipU else part.flipV)
                    layerValues[i].add(if (isFlipped) 1 - value else value)
                }
            }
        }
        faceStarts.add(0)
        for (part in parts) {
            for (face in 0 until source.faceCount) {
                val start = source.faceStarts[face]
                val end = source.faceStarts[face + 1]
                if (part.skipsMerged && (start until end).all { part.vertexMap[source.cornerVertices[it]] == source.cornerVertices[it] }) {
                    continue
                }
                for (i in 0 until end - start) {
                    val corner = if (part.isReversed) end - 1 - i else start + i
                    cornerVertices.add(part.vertexMap[source.cornerVertices[corner]])
                    copyCorner(corner, part)
                }
                smoothFaces[materials.size] = source.smoothFaces[face]
                materials.add(source.faceMaterials[face] + part.materialOffset)
                faceStarts.add(cornerVertices.size)
            }
        }
        for (face in extraFaces) {
            for (i in face.vertices.indices) {
                cornerVertices.add(face.vertices[i])
                copyCorner(face.sourceCorners[i], null)
            }
            smoothFaces[materials.size] = source.smoothFaces[face.sourceFace]
            materials.add(source.faceMaterials[face.sourceFace] + face.materialOffset)
            faceStarts.add(cornerVertices.size)
        }
        val creases = HashMap<Long, Float>()
        val sharpEdges = HashSet<Long>()
        for (part in parts) {
            fun map(edge: Long) = PolyMesh.edgeKey(part.vertexMap[(edge ushr 32).toInt()], part.vertexMap[edge.toInt()])
            source.creases.forEach { (edge, value) -> creases[map(edge)] = value }
            source.sharpEdges.forEach { sharpEdges.add(map(it)) }
        }
        return PolyMesh(positions, faceStarts.array.copyOf(faceStarts.size), cornerVertices.array.copyOf(cornerVertices.size),
            materials.array.copyOf(materials.size), smoothFaces.copyOf(materials.size),
            source.layers.mapIndexed { i, layer -> PolyMesh.Layer(layer.type, layer.name, layerValues[i].array.copyOf(layerValues[i].size)) },
            weights, creases, sharpEdges, source.splitsSharpEdges, source.splitAngle)
    }

    companion object {
        private const val MODE_RENDER = 2
        private const val PARENT_TYPE_MASK = 15
        private const val PARENT_ARMATURE = 4
        private const val PROPERTY_FLOAT = 2

        private const val SHAPE_KEYS_RELATIVE = 1
        private const val SHAPE_KEY_MUTED = 1

        private const val MIRROR_U = 1 shl 1
        private const val MIRROR_V = 1 shl 2
        private const val MIRROR_AXIS_X = 1 shl 3
        private const val MIRROR_VERTEX_GROUPS = 1 shl 6
        private const val MIRROR_NO_MERGE = 1 shl 7

        private const val SUBDIVISION_CATMULL_CLARK = 0
        private const val SUBDIVISION_USE_CREASES = 1 shl 4
        private const val SUBDIVISION_KEEP_CORNERS = 1
        private const val MAX_SUBDIVIDED_FACES = 200000L

        private const val SOLIDIFY_RIM = 1
        private const val SOLIDIFY_EVEN = 1 shl 1
        private const val SOLIDIFY_INVERT_GROUP = 1 shl 3
        private const val SOLIDIFY_FLIP = 1 shl 5
        private const val SOLIDIFY_ONLY_RIM = 1 shl 6
        private const val MIN_EVEN_THICKNESS_COS = 0.01

        private const val ARRAY_OFFSET_CONSTANT = 1
        private const val ARRAY_OFFSET_RELATIVE = 2
        private const val ARRAY_OFFSET_OBJECT = 4
        private const val ARRAY_FIT_LENGTH = 1
        private const val MAX_ARRAY_CORNERS = 4000000

        private const val DEFORM_VERTEX_GROUPS = 1
        private const val DEFORM_PRESERVE_VOLUME = 1 shl 2
        private const val ARMATURE_REST_POSITION = 1
        private const val BONE_NO_DEFORM = 1 shl 12
        private const val MIN_TOTAL_WEIGHT = 1e-4

        private const val EDGE_SPLIT_ANGLE = 1 shl 1
        private const val EDGE_SPLIT_SHARP = 1 shl 2
        private const val DEFAULT_SMOOTH_ANGLE = 0.5235988f

        /** The name of the bone (or group) on the other side of the body, like "Hand.R" for "Hand.L". */
        fun flipSide(name: String): String {
            val base = name.replace(Regex("\\.\\d{3}$"), "")
            val number = name.substring(base.length)
            fun flip(c: Char) = when (c) { 'L' -> 'R'; 'R' -> 'L'; 'l' -> 'r'; 'r' -> 'l'; else -> null }
            if (base.length > 2) {
                if (base[base.length - 2] in ". -_") {
                    flip(base.last())?.let { return base.dropLast(1) + it + number }
                }
                if (base[1] in ". -_") {
                    flip(base[0])?.let { return it + base.drop(1) + number }
                }
            }
            for ((side, other) in listOf("left" to "right", "right" to "left", "Left" to "Right", "Right" to "Left", "LEFT" to "RIGHT", "RIGHT" to "LEFT")) {
                if (base.startsWith(side)) {
                    return other + base.drop(side.length) + number
                }
                if (base.endsWith(side)) {
                    return base.dropLast(side.length) + other + number
                }
            }
            return name
        }
    }
}
