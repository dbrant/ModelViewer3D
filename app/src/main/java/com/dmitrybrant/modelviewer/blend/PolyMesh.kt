package com.dmitrybrant.modelviewer.blend

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sqrt

/*
* A mesh of polygons, as in Blender. The corners of all faces are in one list, in which every face
* has a range, and attributes such as texture coordinates belong to corners.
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
class PolyMesh(
    /** Position of each vertex (3 floats per vertex). */
    val positions: FloatArray,
    /** The first corner of each face, followed by the total number of corners. */
    val faceStarts: IntArray,
    /** The vertex of each corner. */
    val cornerVertices: IntArray,
    /** The index of each face's material, among those of the object. */
    val faceMaterials: IntArray,
    /** Whether each face is shaded smoothly. */
    val smoothFaces: BooleanArray,
    val layers: List<Layer> = emptyList(),
    val weights: VertexWeights? = null,
    /** How sharp edges are when they're subdivided (from 0 to 1), for those that aren't completely smooth. */
    val creases: Map<Long, Float> = emptyMap(),
    /** Edges that are marked as sharp. */
    val sharpEdges: Set<Long> = emptySet(),
    /** Whether smooth shading is interrupted by sharp edges. */
    val splitsSharpEdges: Boolean = true,
    /** The angle (in radians) between faces beyond which smooth shading is interrupted. */
    val splitAngle: Float = NO_SPLIT_ANGLE
) {
    /** Values that belong to the corners of faces, such as texture coordinates or colors. */
    class Layer(val type: LayerType, val name: String, val values: FloatArray)

    enum class LayerType(val size: Int) { UV(2), COLOR(4) }

    /** The groups that each vertex belongs to, which are those from starts[vertex] until starts[vertex + 1]. */
    class VertexWeights(val starts: IntArray, val groups: IntArray, val weights: FloatArray, val groupNames: List<String>) {
        /** The weights of vertices that are copies of the given ones (or that have no weights, if the index is negative). */
        fun select(sources: IntArray, groupMap: (Int, Int) -> Int = { _, group -> group }): VertexWeights {
            val newStarts = IntArray(sources.size + 1)
            for (i in sources.indices) {
                newStarts[i + 1] = newStarts[i] + if (sources[i] < 0) 0 else starts[sources[i] + 1] - starts[sources[i]]
            }
            val newGroups = IntArray(newStarts[sources.size])
            val newWeights = FloatArray(newGroups.size)
            for (i in sources.indices) {
                for (k in 0 until newStarts[i + 1] - newStarts[i]) {
                    newGroups[newStarts[i] + k] = groupMap(i, groups[starts[sources[i]] + k])
                    newWeights[newStarts[i] + k] = weights[starts[sources[i]] + k]
                }
            }
            return VertexWeights(newStarts, newGroups, newWeights, groupNames)
        }
    }

    val vertexCount get() = positions.size / 3
    val faceCount get() = faceStarts.size - 1
    val cornerCount get() = cornerVertices.size
    val triangleCount get() = (0 until faceCount).sumOf { maxOf(faceStarts[it + 1] - faceStarts[it] - 2, 0) }

    fun copy(
        positions: FloatArray = this.positions,
        layers: List<Layer> = this.layers,
        splitsSharpEdges: Boolean = this.splitsSharpEdges,
        splitAngle: Float = this.splitAngle
    ) = PolyMesh(positions, faceStarts, cornerVertices, faceMaterials, smoothFaces, layers, weights, creases, sharpEdges,
        splitsSharpEdges, splitAngle)

    /** The corner after the given one in its face. */
    fun nextCorner(face: Int, corner: Int) = if (corner + 1 < faceStarts[face + 1]) corner + 1 else faceStarts[face]

    fun previousCorner(face: Int, corner: Int) = if (corner > faceStarts[face]) corner - 1 else faceStarts[face + 1] - 1

    /** The normal of each face (3 floats per face). */
    fun faceNormals(): FloatArray {
        val normals = FloatArray(faceCount * 3)
        for (face in 0 until faceCount) {
            // The sum of the cross products of the edges (Newell's method), which also suits faces that aren't flat or convex.
            var x = 0.0
            var y = 0.0
            var z = 0.0
            for (corner in faceStarts[face] until faceStarts[face + 1]) {
                val a = cornerVertices[corner] * 3
                val b = cornerVertices[nextCorner(face, corner)] * 3
                x += (positions[a + 1] - positions[b + 1]).toDouble() * (positions[a + 2] + positions[b + 2])
                y += (positions[a + 2] - positions[b + 2]).toDouble() * (positions[a] + positions[b])
                z += (positions[a] - positions[b]).toDouble() * (positions[a + 1] + positions[b + 1])
            }
            val length = sqrt(x * x + y * y + z * z)
            if (length > 0) {
                normals[face * 3] = (x / length).toFloat()
                normals[face * 3 + 1] = (y / length).toFloat()
                normals[face * 3 + 2] = (z / length).toFloat()
            }
        }
        return normals
    }

    /** The angle at a corner of a face, in radians. */
    private fun cornerAngle(face: Int, corner: Int): Float {
        val v = cornerVertices[corner] * 3
        val a = cornerVertices[previousCorner(face, corner)] * 3
        val b = cornerVertices[nextCorner(face, corner)] * 3
        val ax = positions[a] - positions[v]
        val ay = positions[a + 1] - positions[v + 1]
        val az = positions[a + 2] - positions[v + 2]
        val bx = positions[b] - positions[v]
        val by = positions[b + 1] - positions[v + 1]
        val bz = positions[b + 2] - positions[v + 2]
        val lengths = sqrt((ax * ax + ay * ay + az * az).toDouble() * (bx * bx + by * by + bz * bz))
        return if (lengths > 0) acos(((ax * bx + ay * by + az * bz) / lengths).coerceIn(-1.0, 1.0)).toFloat() else 0f
    }

    /** The normal of each vertex (3 floats per vertex), which is the average of its faces', by their angles at the vertex. */
    fun vertexNormals(faceNormals: FloatArray = faceNormals()): FloatArray {
        val normals = FloatArray(positions.size)
        accumulateNormals(normals, faceNormals) { cornerVertices[it] }
        return normals
    }

    private inline fun accumulateNormals(normals: FloatArray, faceNormals: FloatArray, target: (Int) -> Int) {
        for (face in 0 until faceCount) {
            for (corner in faceStarts[face] until faceStarts[face + 1]) {
                val angle = cornerAngle(face, corner)
                val t = target(corner) * 3
                for (k in 0 until 3) {
                    normals[t + k] += faceNormals[face * 3 + k] * angle
                }
            }
        }
        for (i in normals.indices step 3) {
            val length = sqrt(normals[i] * normals[i] + normals[i + 1] * normals[i + 1] + normals[i + 2] * normals[i + 2])
            if (length > 0) {
                for (k in 0 until 3) {
                    normals[i + k] /= length
                }
            }
        }
    }

    /** The normal of each corner (3 floats per corner), for shading. */
    fun cornerNormals(): FloatArray {
        val faceNormals = faceNormals()
        val hasSmooth = smoothFaces.any { it }
        val hasFlat = smoothFaces.any { !it }
        val normals: FloatArray
        if (!hasSmooth) {
            normals = FloatArray(cornerCount * 3)
        } else if (!hasFlat && splitAngle >= NO_SPLIT_ANGLE && (sharpEdges.isEmpty() || !splitsSharpEdges)) {
            val vertexNormals = vertexNormals(faceNormals)
            normals = FloatArray(cornerCount * 3) { vertexNormals[cornerVertices[it / 3] * 3 + it % 3] }
        } else {
            // Corners at the same vertex share a normal if they're connected by smooth edges.
            val groups = smoothCornerGroups(faceNormals)
            val groupNormals = FloatArray(cornerCount * 3)
            accumulateNormals(groupNormals, faceNormals) { groups[it] }
            normals = FloatArray(cornerCount * 3) { groupNormals[groups[it / 3] * 3 + it % 3] }
        }
        for (face in 0 until faceCount) {
            for (corner in faceStarts[face] until faceStarts[face + 1]) {
                if (!smoothFaces[face] || (normals[corner * 3] == 0f && normals[corner * 3 + 1] == 0f && normals[corner * 3 + 2] == 0f)) {
                    System.arraycopy(faceNormals, face * 3, normals, corner * 3, 3)
                }
            }
        }
        return normals
    }

    /** Finds which corners share their normals, and returns a corner for each corner that represents its group. */
    private fun smoothCornerGroups(faceNormals: FloatArray): IntArray {
        val parents = IntArray(cornerCount) { it }
        fun find(corner: Int): Int {
            var c = corner
            while (parents[c] != c) {
                parents[c] = parents[parents[c]]
                c = parents[c]
            }
            return c
        }
        val minCos = if (splitAngle >= NO_SPLIT_ANGLE) -2f else cos(splitAngle)
        val edges = EdgeTable(this)
        // The first corner of each edge, and the faces of the first two corners.
        val firstCorner = IntArray(edges.count) { -1 }
        val firstFace = IntArray(edges.count)
        for (face in 0 until faceCount) {
            for (corner in faceStarts[face] until faceStarts[face + 1]) {
                val edge = edges.cornerEdges[corner]
                if (firstCorner[edge] < 0) {
                    firstCorner[edge] = corner
                    firstFace[edge] = face
                    continue
                }
                val other = firstCorner[edge]
                val otherFace = firstFace[edge]
                if (!edges.isManifold(edge) || !smoothFaces[face] || !smoothFaces[otherFace]) {
                    continue
                }
                if (splitsSharpEdges && sharpEdges.isNotEmpty() && edgeKey(edges.vertex1[edge], edges.vertex2[edge]) in sharpEdges) {
                    continue
                }
                var dot = 0f
                for (k in 0 until 3) {
                    dot += faceNormals[face * 3 + k] * faceNormals[otherFace * 3 + k]
                }
                if (dot < minCos) {
                    continue
                }
                // The faces go along the edge in opposite directions.
                parents[find(corner)] = find(nextCorner(otherFace, other))
                parents[find(nextCorner(face, corner))] = find(other)
            }
        }
        return IntArray(cornerCount) { find(it) }
    }

    /** Splits a face into triangles, and calls the function with the three corners of each. */
    inline fun forEachTriangle(face: Int, faceNormals: FloatArray, action: (Int, Int, Int) -> Unit) {
        val start = faceStarts[face]
        val size = faceStarts[face + 1] - start
        when {
            size < 3 -> return
            size == 3 -> action(start, start + 1, start + 2)
            else -> {
                val triangles = triangulate(face, faceNormals)
                for (i in triangles.indices step 3) {
                    action(start + triangles[i], start + triangles[i + 1], start + triangles[i + 2])
                }
            }
        }
    }

    /** Splits a face of more than three corners into triangles, by the indices of the corners in the face. */
    fun triangulate(face: Int, faceNormals: FloatArray): IntArray {
        val start = faceStarts[face]
        val size = faceStarts[face + 1] - start
        // Project the face onto the plane of the axes that it faces the least, such that it stays counterclockwise.
        val nx = faceNormals[face * 3]
        val ny = faceNormals[face * 3 + 1]
        val nz = faceNormals[face * 3 + 2]
        val axis1: Int
        val axis2: Int
        val positive: Boolean
        if (abs(nx) > abs(ny) && abs(nx) > abs(nz)) {
            axis1 = 1; axis2 = 2; positive = nx > 0
        } else if (abs(ny) > abs(nz)) {
            axis1 = 2; axis2 = 0; positive = ny > 0
        } else {
            axis1 = 0; axis2 = 1; positive = nz > 0
        }
        fun u(i: Int) = positions[cornerVertices[start + i] * 3 + axis1].toDouble()
        fun v(i: Int) = positions[cornerVertices[start + i] * 3 + axis2].toDouble() * if (positive) 1 else -1
        // Twice the area of a triangle, which is negative if it's clockwise.
        fun area(a: Int, b: Int, c: Int) = (u(b) - u(a)) * (v(c) - v(a)) - (u(c) - u(a)) * (v(b) - v(a))

        if (size == 4) {
            // A quad can be split either way, unless it's concave.
            return if (area(0, 1, 2) >= 0 && area(0, 2, 3) >= 0) intArrayOf(0, 1, 2, 0, 2, 3) else intArrayOf(0, 1, 3, 1, 2, 3)
        }
        if (size > MAX_CLIPPED_CORNERS || (0 until size).all { area(it, (it + 1) % size, (it + 2) % size) >= 0 }) {
            return IntArray((size - 2) * 3) { if (it % 3 == 0) 0 else it / 3 + it % 3 }
        }
        // Clip off corners that stick out, and whose triangles have no other corners inside.
        val result = IntArray((size - 2) * 3)
        val remaining = (0 until size).toMutableList()
        var count = 0
        while (remaining.size > 3) {
            val n = remaining.size
            var ear = remaining.indices.firstOrNull { i ->
                val a = remaining[(i + n - 1) % n]
                val b = remaining[i]
                val c = remaining[(i + 1) % n]
                area(a, b, c) > 0 && remaining.none { p ->
                    p != a && p != b && p != c && area(a, b, p) >= 0 && area(b, c, p) >= 0 && area(c, a, p) >= 0 &&
                            // Corners may touch, as where a hole is connected to the outline.
                            !samePoint(p, a, ::u, ::v) && !samePoint(p, b, ::u, ::v) && !samePoint(p, c, ::u, ::v)
                }
            }
            // If there's none (as when the face intersects itself), clip any that's not inverted.
            ear = ear ?: remaining.indices.firstOrNull { i -> area(remaining[(i + n - 1) % n], remaining[i], remaining[(i + 1) % n]) >= 0 } ?: 0
            result[count++] = remaining[(ear + n - 1) % n]
            result[count++] = remaining[ear]
            result[count++] = remaining[(ear + 1) % n]
            remaining.removeAt(ear)
        }
        for (i in 0 until 3) {
            result[count++] = remaining[i]
        }
        return result
    }

    private inline fun samePoint(a: Int, b: Int, u: (Int) -> Double, v: (Int) -> Double) = u(a) == u(b) && v(a) == v(b)

    companion object {
        const val NO_SPLIT_ANGLE = Math.PI.toFloat()

        // Clipping takes quadratic time (or worse), so faces with more corners than this are assumed to be convex.
        private const val MAX_CLIPPED_CORNERS = 5000

        /** Identifies an edge by its two vertices, in either order. */
        fun edgeKey(v1: Int, v2: Int) = if (v1 < v2) (v1.toLong() shl 32) or v2.toLong() else (v2.toLong() shl 32) or v1.toLong()
    }
}

/** The edges of the faces of a mesh. */
class EdgeTable(mesh: PolyMesh) {
    /** The edge from each corner to the next one of its face. */
    val cornerEdges = IntArray(mesh.cornerCount)
    var count = 0
        private set
    val vertex1: IntArray
    val vertex2: IntArray
    /** The number of faces that each edge has. */
    val faceCounts: IntArray
    /** How many more faces go along each edge from its first vertex to its second one, than the other way around. */
    private val directions: IntArray

    init {
        // A hash table of edges, with open addressing.
        val capacity = Integer.highestOneBit(maxOf(mesh.cornerCount, 8)) * 4
        val keys = LongArray(capacity)
        val values = IntArray(capacity) { -1 }
        val v1 = IntArray(mesh.cornerCount)
        val v2 = IntArray(mesh.cornerCount)
        val faces = IntArray(mesh.cornerCount)
        directions = IntArray(mesh.cornerCount)
        for (face in 0 until mesh.faceCount) {
            for (corner in mesh.faceStarts[face] until mesh.faceStarts[face + 1]) {
                val a = mesh.cornerVertices[corner]
                val b = mesh.cornerVertices[mesh.nextCorner(face, corner)]
                val key = PolyMesh.edgeKey(a, b)
                val hash = key * -0x61c8864680b583ebL
                var slot = (hash ushr 32).toInt() and (capacity - 1)
                while (values[slot] >= 0 && keys[slot] != key) {
                    slot = (slot + 1) and (capacity - 1)
                }
                if (values[slot] < 0) {
                    keys[slot] = key
                    values[slot] = count
                    v1[count] = a
                    v2[count] = b
                    count++
                }
                cornerEdges[corner] = values[slot]
                faces[values[slot]]++
                directions[values[slot]] += if (a == v1[values[slot]]) 1 else -1
            }
        }
        vertex1 = v1.copyOf(count)
        vertex2 = v2.copyOf(count)
        faceCounts = faces.copyOf(count)
    }

    /** Whether an edge has exactly two faces, which face the same side. */
    fun isManifold(edge: Int) = faceCounts[edge] == 2 && directions[edge] == 0
}
