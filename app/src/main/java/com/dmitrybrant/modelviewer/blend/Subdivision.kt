package com.dmitrybrant.modelviewer.blend

import kotlin.math.min

/*
* Subdivides meshes into smoother ones, as Blender's Subdivision Surface modifier does, with the
* algorithm of Catmull and Clark. Edges at the boundary of the mesh stay on a smooth curve of
* their own, as do creased edges, by how sharp they are.
*
* Info: https://graphics.pixar.com/opensubdiv/docs/subdivision_surfaces.html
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
object Subdivision {
    // Edges of this sharpness stay sharp, however often they're subdivided.
    private const val INFINITE_SHARPNESS = 10f

    /**
     * Subdivides a mesh the given number of times.
     *
     * @param isSmooth Whether to smooth the shape, instead of only splitting its faces.
     * @param usesCreases Whether creased edges stay sharp.
     * @param keepsCorners Whether corners at the boundary (that have only one face) stay in place.
     */
    fun subdivide(mesh: PolyMesh, levels: Int, isSmooth: Boolean = true, usesCreases: Boolean = true, keepsCorners: Boolean = false): PolyMesh {
        if (levels <= 0 || mesh.faceCount == 0) {
            return mesh
        }
        var result = mesh
        var sharpness: Map<Long, Float> = HashMap()
        if (usesCreases && isSmooth) {
            sharpness = mesh.creases.mapValues { it.value * it.value * INFINITE_SHARPNESS }
        }
        for (i in 0 until levels) {
            val step = Step(result, sharpness, isSmooth, keepsCorners && i == 0)
            result = step.refine()
            sharpness = step.childSharpness
        }
        // Subdividing further only moves vertices closer to where they'd end up, so they're moved there right away.
        return if (isSmooth) Step(result, sharpness, true, false).limit() else result
    }

    private class Step(private val mesh: PolyMesh, private val creaseSharpness: Map<Long, Float>, private val isSmooth: Boolean,
                       private val keepsCorners: Boolean) {
        val childSharpness = HashMap<Long, Float>()

        private val edges = EdgeTable(mesh)
        private val vertexCount = mesh.vertexCount
        private val positions = mesh.positions
        private val edgeSharpness = FloatArray(edges.count)
        /** The number of edges of each vertex, and of those that are sharp. */
        private val valences = IntArray(vertexCount)
        private val sharpCounts = IntArray(vertexCount)
        private val sharpnessSums = FloatArray(vertexCount)
        /** The sum of the other ends of the sharp edges of each vertex. */
        private val sharpNeighborSums = FloatArray(vertexCount * 3)
        /** Vertices that don't move, because the faces around them don't fit together. */
        private val isFixed = BooleanArray(vertexCount)

        init {
            val nonManifoldCounts = IntArray(vertexCount)
            val boundaryCounts = IntArray(vertexCount)
            for (e in 0 until edges.count) {
                val v1 = edges.vertex1[e]
                val v2 = edges.vertex2[e]
                // Edges at the boundary, or whose faces don't fit together, are always sharp.
                val sharpness = when {
                    !edges.isManifold(e) -> INFINITE_SHARPNESS
                    creaseSharpness.isEmpty() -> 0f
                    else -> creaseSharpness[PolyMesh.edgeKey(v1, v2)] ?: 0f
                }
                edgeSharpness[e] = sharpness
                valences[v1]++
                valences[v2]++
                if (!edges.isManifold(e)) {
                    val counts = if (edges.faceCounts[e] == 1) boundaryCounts else nonManifoldCounts
                    counts[v1]++
                    counts[v2]++
                }
                if (sharpness > 0) {
                    for ((v, other) in arrayOf(Pair(v1, v2), Pair(v2, v1))) {
                        sharpCounts[v]++
                        sharpnessSums[v] += sharpness
                        for (k in 0 until 3) {
                            sharpNeighborSums[v * 3 + k] += positions[other * 3 + k]
                        }
                    }
                }
            }
            val faceCounts = IntArray(vertexCount)
            mesh.cornerVertices.forEach { faceCounts[it]++ }
            for (v in 0 until vertexCount) {
                // Where other faces are attached along a line of edges, the vertices still move along that line.
                val isInsideLine = nonManifoldCounts[v] == 2 && boundaryCounts[v] == 0 && faceCounts[v] > valences[v]
                isFixed[v] = nonManifoldCounts[v] > 0 && !isInsideLine
            }
        }

        fun refine(): PolyMesh {
            val faceCount = mesh.faceCount
            val edgeStart = vertexCount
            val faceStart = vertexCount + edges.count
            val newPositions = FloatArray((faceStart + faceCount) * 3)

            // Every face gets a point at its center.
            val faceSums = FloatArray(if (isSmooth) edges.count * 3 else 0)
            val vertexFaceSums = FloatArray(if (isSmooth) vertexCount * 3 else 0)
            for (face in 0 until faceCount) {
                val start = mesh.faceStarts[face]
                val end = mesh.faceStarts[face + 1]
                val p = (faceStart + face) * 3
                for (k in 0 until 3) {
                    var sum = 0f
                    for (corner in start until end) {
                        sum += positions[mesh.cornerVertices[corner] * 3 + k]
                    }
                    newPositions[p + k] = if (end > start) sum / (end - start) else 0f
                }
                if (isSmooth) {
                    for (corner in start until end) {
                        for (k in 0 until 3) {
                            faceSums[edges.cornerEdges[corner] * 3 + k] += newPositions[p + k]
                            vertexFaceSums[mesh.cornerVertices[corner] * 3 + k] += newPositions[p + k]
                        }
                    }
                }
            }

            // Every edge gets a point in between its ends and the centers of its faces, or just its ends if it's sharp.
            val midpointSums = FloatArray(if (isSmooth) vertexCount * 3 else 0)
            for (e in 0 until edges.count) {
                val v1 = edges.vertex1[e]
                val v2 = edges.vertex2[e]
                val sharp = if (isSmooth) min(edgeSharpness[e], 1f) else 1f
                for (k in 0 until 3) {
                    val ends = positions[v1 * 3 + k] + positions[v2 * 3 + k]
                    var value = ends / 2
                    if (isSmooth) {
                        midpointSums[v1 * 3 + k] += value
                        midpointSums[v2 * 3 + k] += value
                        if (sharp < 1) {
                            value = value * sharp + (ends + faceSums[e * 3 + k]) / 4 * (1 - sharp)
                        }
                    }
                    newPositions[(edgeStart + e) * 3 + k] = value
                }
                if (edgeSharpness[e] > 0) {
                    val next = if (edgeSharpness[e] >= INFINITE_SHARPNESS) INFINITE_SHARPNESS else edgeSharpness[e] - 1
                    if (next > 0 && edges.isManifold(e)) {
                        childSharpness[PolyMesh.edgeKey(v1, edgeStart + e)] = next
                        childSharpness[PolyMesh.edgeKey(v2, edgeStart + e)] = next
                    }
                }
            }

            for (v in 0 until vertexCount) {
                val n = valences[v]
                val sharpCount = sharpCounts[v]
                for (k in 0 until 3) {
                    val i = v * 3 + k
                    val p = positions[i]
                    if (!isSmooth || n < 2 || isFixed[v] || (keepsCorners && n == 2)) {
                        newPositions[i] = p
                        continue
                    }
                    val smooth = (vertexFaceSums[i] / n + 2 * midpointSums[i] / n + (n - 3) * p) / n
                    val sharp = if (sharpCount == 2) (6 * p + sharpNeighborSums[i]) / 8 else p
                    newPositions[i] = if (sharpCount < 2) smooth else {
                        val weight = min(sharpnessSums[v] / sharpCount, 1f)
                        sharp * weight + smooth * (1 - weight)
                    }
                }
            }

            // Every corner becomes a quad, of its vertex, the edge after it, the center of the face, and the edge before it.
            val cornerCount = mesh.cornerCount
            val cornerVertices = IntArray(cornerCount * 4)
            val materials = IntArray(cornerCount)
            val smoothFaces = BooleanArray(cornerCount)
            for (face in 0 until faceCount) {
                for (corner in mesh.faceStarts[face] until mesh.faceStarts[face + 1]) {
                    cornerVertices[corner * 4] = mesh.cornerVertices[corner]
                    cornerVertices[corner * 4 + 1] = edgeStart + edges.cornerEdges[corner]
                    cornerVertices[corner * 4 + 2] = faceStart + face
                    cornerVertices[corner * 4 + 3] = edgeStart + edges.cornerEdges[mesh.previousCorner(face, corner)]
                    materials[corner] = mesh.faceMaterials[face]
                    smoothFaces[corner] = mesh.smoothFaces[face]
                }
            }
            val sharpEdges = HashSet<Long>()
            if (mesh.sharpEdges.isNotEmpty()) {
                for (e in 0 until edges.count) {
                    if (PolyMesh.edgeKey(edges.vertex1[e], edges.vertex2[e]) in mesh.sharpEdges) {
                        sharpEdges.add(PolyMesh.edgeKey(edges.vertex1[e], edgeStart + e))
                        sharpEdges.add(PolyMesh.edgeKey(edges.vertex2[e], edgeStart + e))
                    }
                }
            }
            return PolyMesh(newPositions, IntArray(cornerCount + 1) { it * 4 }, cornerVertices, materials, smoothFaces,
                mesh.layers.map { PolyMesh.Layer(it.type, it.name, refineLayer(it)) }, null, emptyMap(), sharpEdges,
                mesh.splitsSharpEdges, mesh.splitAngle)
        }

        private fun refineLayer(layer: PolyMesh.Layer): FloatArray {
            val size = layer.type.size
            val values = layer.values
            val result = FloatArray(values.size * 4)
            for (face in 0 until mesh.faceCount) {
                val start = mesh.faceStarts[face]
                val end = mesh.faceStarts[face + 1]
                for (k in 0 until size) {
                    var sum = 0f
                    for (corner in start until end) {
                        sum += values[corner * size + k]
                    }
                    for (corner in start until end) {
                        val value = values[corner * size + k]
                        result[(corner * 4) * size + k] = value
                        result[(corner * 4 + 1) * size + k] = (value + values[mesh.nextCorner(face, corner) * size + k]) / 2
                        result[(corner * 4 + 2) * size + k] = sum / (end - start)
                        result[(corner * 4 + 3) * size + k] = (value + values[mesh.previousCorner(face, corner) * size + k]) / 2
                    }
                }
            }
            return result
        }

        /** Moves the vertices of the mesh (which must consist of quads) to where they'd be if it was subdivided indefinitely. */
        fun limit(): PolyMesh {
            // The sums of the vertices along the edges of each vertex, and of those that are diagonally across its faces.
            val edgeSums = FloatArray(positions.size)
            val diagonalSums = FloatArray(positions.size)
            for (e in 0 until edges.count) {
                for (k in 0 until 3) {
                    edgeSums[edges.vertex1[e] * 3 + k] += positions[edges.vertex2[e] * 3 + k]
                    edgeSums[edges.vertex2[e] * 3 + k] += positions[edges.vertex1[e] * 3 + k]
                }
            }
            for (corner in 0 until mesh.cornerCount) {
                val opposite = corner / 4 * 4 + (corner + 2) % 4
                for (k in 0 until 3) {
                    diagonalSums[mesh.cornerVertices[corner] * 3 + k] += positions[mesh.cornerVertices[opposite] * 3 + k]
                }
            }
            val result = FloatArray(positions.size) {
                val v = it / 3
                val n = valences[v]
                when {
                    n < 2 || isFixed[v] || sharpCounts[v] > 2 -> positions[it]
                    sharpCounts[v] == 2 -> (4 * positions[it] + sharpNeighborSums[it]) / 6
                    else -> (n * n * positions[it] + 4 * edgeSums[it] + diagonalSums[it]) / (n * (n + 5))
                }
            }
            return mesh.copy(positions = result)
        }
    }
}
