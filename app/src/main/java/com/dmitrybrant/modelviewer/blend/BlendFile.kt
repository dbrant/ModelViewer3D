package com.dmitrybrant.modelviewer.blend

import com.dmitrybrant.modelviewer.util.ZstdInputStream
import java.io.BufferedInputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.GZIPInputStream

/*
* Reads the structure of a Blender (.blend) file, which is a dump of Blender's data structures in
* memory: a sequence of blocks, each of which has an array of structs, and the address where it
* used to be, by which other blocks point to it. The layout of all structs is described in the
* last block of the file (the "DNA"), so files from any version of Blender can be read by looking
* up fields by name, whatever their size, order, and byte order.
*
* The file may be compressed with gzip (before Blender 3.0) or Zstandard.
*
* Info on the format: https://developer.blender.org/docs/features/core/blendfile/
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
class BlendFile private constructor(input: InputStream) {
    /** The version of Blender that wrote the file, such as 279 for 2.79, or 402 for 4.2. */
    val version: Int
    private val pointerSize: Int
    private val byteOrder: ByteOrder
    private val hasLargeHeaders: Boolean

    private val structTypes: Array<StructType>
    private val structsByName: Map<String, StructType>

    /**
     * The data-blocks of the file (such as objects and meshes), by their addresses. Addresses of
     * other blocks are only unique among the blocks of the same data-block.
     */
    private val dataBlocks = LinkedHashMap<Long, Block>()

    init {
        val header = ByteArray(12)
        readFully(input, header)
        if (String(header, 0, 7, Charsets.ISO_8859_1) != "BLENDER") {
            throw IOException("Not a Blender file.")
        }
        when (header[7].toInt().toChar()) {
            '_', '-' -> {
                pointerSize = if (header[7] == '_'.code.toByte()) 4 else 8
                byteOrder = if (header[8] == 'V'.code.toByte()) ByteOrder.BIG_ENDIAN else ByteOrder.LITTLE_ENDIAN
                hasLargeHeaders = false
                version = String(header, 9, 3, Charsets.ISO_8859_1).toIntOrNull() ?: throw IOException("Invalid Blender file version.")
            }
            else -> {
                // Since version 5.0, the header is "BLENDER", the size of the header, "-", the version of
                // the format, "v", and the version of Blender (e.g. BLENDER17-01v0502).
                val headerSize = String(header, 7, 2, Charsets.ISO_8859_1).toIntOrNull() ?: throw IOException("Invalid Blender file header.")
                val rest = ByteArray((headerSize - header.size).coerceAtLeast(0))
                readFully(input, rest)
                val text = String(header + rest, Charsets.ISO_8859_1)
                if (text.substring(9, 12) != "-01") {
                    throw IOException("Unsupported version of the Blender file format: ${text.substring(9)}")
                }
                pointerSize = 8
                byteOrder = ByteOrder.LITTLE_ENDIAN
                hasLargeHeaders = true
                version = text.substringAfter('v').take(4).toIntOrNull() ?: throw IOException("Invalid Blender file version.")
            }
        }
        structTypes = readBlocks(input)
        structsByName = structTypes.associateBy { it.name }
    }

    private fun readBlocks(input: InputStream): Array<StructType> {
        var dna: ByteBuffer? = null
        var owner: Block? = null
        var skipData = false
        val headerBytes = ByteArray(if (hasLargeHeaders) 32 else 16 + pointerSize)
        val header = ByteBuffer.wrap(headerBytes).order(byteOrder)
        while (true) {
            // The header of the last block may be incomplete in old files.
            readFully(input, headerBytes, 0, 4)
            // Codes of two letters are padded with zeros, which come first in big-endian files.
            val code = String(headerBytes, 0, 4, Charsets.ISO_8859_1).trim('\u0000')
            if (code == "ENDB") {
                break
            }
            readFully(input, headerBytes, 4, headerBytes.size - 4)
            val address: Long
            val length: Long
            val structIndex: Int
            val count: Long
            if (hasLargeHeaders) {
                structIndex = header.getInt(4)
                address = header.getLong(8)
                length = header.getLong(16)
                count = header.getLong(24)
            } else {
                length = header.getInt(4).toLong()
                address = if (pointerSize == 8) header.getLong(8) else header.getInt(8).toLong() and 0xffffffffL
                structIndex = header.getInt(8 + pointerSize)
                count = header.getInt(12 + pointerSize).toLong()
            }
            if (length !in 0..Int.MAX_VALUE || count !in 0..Int.MAX_VALUE) {
                throw IOException("Invalid block size in Blender file.")
            }
            if (code != "DATA") {
                // Data that follows a data-block belongs to it. That of windows, brushes, and sounds isn't needed.
                skipData = code in SKIPPED_CODES
            }
            if (skipData) {
                skipFully(input, length)
                continue
            }
            val data = ByteBuffer.wrap(readBytes(input, length.toInt())).order(byteOrder)
            if (code == "DNA1") {
                dna = data
                continue
            }
            val block = Block(this, code, structIndex, count.toInt(), data, owner)
            if (code == "DATA") {
                owner?.data?.put(address, block)
            } else {
                owner = block
                dataBlocks[address] = block
            }
        }
        return parseDna(dna ?: throw IOException("Blender file has no description of its structure."))
    }

    private fun parseDna(dna: ByteBuffer): Array<StructType> {
        fun expect(tag: String) {
            // Every section is aligned to 4 bytes.
            dna.position((dna.position() + 3) and 3.inv())
            val bytes = ByteArray(4)
            dna.get(bytes)
            if (String(bytes, Charsets.ISO_8859_1) != tag) {
                throw IOException("Invalid structure description in Blender file.")
            }
        }
        fun readStrings() = Array(dna.int) {
            val start = dna.position()
            while (dna.get().toInt() != 0) { /* find the terminator */ }
            String(dna.array(), start, dna.position() - 1 - start, Charsets.ISO_8859_1)
        }
        fun unsignedShort() = dna.short.toInt() and 0xffff

        expect("SDNA")
        expect("NAME")
        val names = readStrings()
        expect("TYPE")
        val types = readStrings()
        expect("TLEN")
        val sizes = IntArray(types.size) { unsignedShort() }
        expect("STRC")
        return Array(dna.int) {
            val type = unsignedShort()
            val fields = HashMap<String, Field>()
            var offset = 0
            for (i in 0 until unsignedShort()) {
                val fieldType = unsignedShort()
                val fullName = names[unsignedShort()]
                // Names look like "co[3]", "*next", "**mat", or "(*func)()".
                val isPointer = fullName.startsWith("*") || fullName.startsWith("(*")
                val name = fullName.trimStart('*', '(').takeWhile { it != '[' && it != ')' }
                val length = Regex("\\[(\\d+)]").findAll(fullName).fold(1) { n, match -> n * match.groupValues[1].toInt() }
                val elementSize = if (isPointer) pointerSize else sizes[fieldType]
                fields[name] = Field(offset, if (isPointer) "" else types[fieldType], isPointer, elementSize, length)
                offset += elementSize * length
            }
            StructType(types[type], sizes[type], fields)
        }
    }

    fun structType(name: String) = structsByName[name]

    /** Returns the data-blocks with the given code, such as "OB" for objects. */
    fun dataBlocks(code: String): List<Struct> = dataBlocks.values.filter { it.code == code }.mapNotNull { it.struct() }

    class Field(val offset: Int, val type: String, val isPointer: Boolean, val elementSize: Int, val length: Int)

    class StructType(val name: String, val size: Int, val fields: Map<String, Field>)

    class Block(val file: BlendFile, val code: String, private val structIndex: Int, val count: Int, val bytes: ByteBuffer, owner: Block?) {
        /** The data-block that this block belongs to, or null if it's a data-block itself. */
        val owner = if (code == "DATA") owner else null

        /** The other blocks of this data-block, by their addresses. */
        val data = HashMap<Long, Block>()

        val type get() = file.structTypes.getOrNull(structIndex)

        fun struct(index: Int = 0): Struct? = struct(type, index)

        /** The block as a struct of the given type, for blocks that were written without their type. */
        fun structAs(typeName: String): Struct? = struct(file.structType(typeName), 0)

        private fun struct(type: StructType?, index: Int): Struct? {
            if (type == null) {
                return null
            }
            return Struct(this, type, index * type.size).takeIf { index >= 0 && (index + 1L) * type.size <= bytes.capacity() }
        }

        fun find(address: Long): Block? = if (address == 0L) null else (owner ?: this).data[address] ?: file.dataBlocks[address]

        /** The blocks that this block's array of pointers point to. */
        fun pointers(): List<Block?> {
            return List(bytes.capacity() / file.pointerSize) { find(readPointer(it * file.pointerSize)) }
        }

        fun readPointer(offset: Int): Long {
            return if (file.pointerSize == 8) bytes.getLong(offset) else bytes.getInt(offset).toLong() and 0xffffffffL
        }
    }

    /** A struct in a block. Fields that the struct doesn't have, in the version that wrote the file, are null or 0. */
    class Struct(val block: Block, val type: StructType, val offset: Int) {
        val file get() = block.file

        /** The name of a data-block, without the two letters of its type. */
        val idName get() = struct("id")?.string("name").orEmpty().drop(2)

        fun has(name: String) = name in type.fields

        fun number(name: String, index: Int = 0): Double {
            val field = type.fields[name] ?: return 0.0
            if (index !in 0 until field.length) {
                return 0.0
            }
            return readNumber(block.bytes, offset + field.offset + index * field.elementSize, field.type)
        }

        fun int(name: String, index: Int = 0) = number(name, index).toInt()

        fun numbers(name: String) = DoubleArray(type.fields[name]?.length ?: 0) { number(name, it) }

        /** The three numbers of a vector, which are all the default if there's no such field. */
        fun vector(name: String, default: Double = 0.0) = numbers(name).takeIf { it.size == 3 } ?: DoubleArray(3) { default }

        /** A column-major 4x4 matrix, or null if there's no such field. */
        fun matrix(name: String) = numbers(name).takeIf { it.size == 16 }

        fun string(name: String): String {
            val field = type.fields[name] ?: return ""
            val start = offset + field.offset
            var end = start
            while (end < start + field.length && block.bytes.get(end).toInt() != 0) {
                end++
            }
            return String(block.bytes.array(), start, end - start, Charsets.UTF_8)
        }

        /** The text that a field points to. */
        fun stringAt(name: String): String? {
            val bytes = pointer(name)?.bytes?.array() ?: return null
            val end = bytes.indexOf(0).let { if (it < 0) bytes.size else it }
            return String(bytes, 0, end, Charsets.UTF_8)
        }

        /** A struct that's inside of this one. */
        fun struct(name: String): Struct? {
            val field = type.fields[name]?.takeUnless { it.isPointer } ?: return null
            return Struct(block, file.structType(field.type) ?: return null, offset + field.offset)
        }

        /** The block that a field points to. */
        fun pointer(name: String): Block? {
            val field = type.fields[name]?.takeIf { it.isPointer } ?: return null
            return block.find(block.readPointer(offset + field.offset))
        }

        /** The blocks that an array of pointers in this struct point to. */
        fun pointers(name: String): List<Block?> {
            val field = type.fields[name]?.takeIf { it.isPointer } ?: return emptyList()
            return List(field.length) { block.find(block.readPointer(offset + field.offset + it * field.elementSize)) }
        }

        /** The struct that a field points to. */
        fun target(name: String) = pointer(name)?.struct()

        /** The structs of a linked list. */
        fun list(name: String): List<Struct> {
            val result = mutableListOf<Struct>()
            val visited = HashSet<Block>()
            var item = struct(name)?.target("first")
            while (item != null && visited.add(item.block)) {
                result.add(item)
                // The pointer to the next item is always first, although it may be in a struct inside of the item.
                item = block.find(item.block.readPointer(item.offset))?.struct()
            }
            return result
        }

        override fun equals(other: Any?) = other is Struct && other.block === block && other.offset == offset && other.type === type

        override fun hashCode() = System.identityHashCode(block) * 31 + offset
    }

    companion object {
        /** Data-blocks that have nothing to do with models: windows, screens, workspaces, brushes, sounds, and thumbnails. */
        private val SKIPPED_CODES = setOf("WM", "WN", "SN", "SR", "WS", "BR", "PL", "PC", "SO", "REND", "TEST")
        private const val CHUNK_SIZE = 0x100000

        fun read(input: InputStream): BlendFile {
            val buffered = BufferedInputStream(input, 0x10000)
            buffered.mark(4)
            val magic = ByteArray(4)
            readFully(buffered, magic)
            buffered.reset()
            val isZstd = (ByteBuffer.wrap(magic).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xffffffffL) == ZstdInputStream.FRAME_MAGIC
            return BlendFile(when {
                isZstd -> ZstdInputStream(buffered)
                magic[0] == 0x1f.toByte() && magic[1] == 0x8b.toByte() -> GZIPInputStream(buffered, 0x10000)
                else -> buffered
            })
        }

        fun readNumber(bytes: ByteBuffer, pos: Int, type: String): Double {
            return when (type) {
                "float" -> bytes.getFloat(pos).toDouble()
                "int", "int32_t" -> bytes.getInt(pos).toDouble()
                "short", "int16_t" -> bytes.getShort(pos).toDouble()
                "ushort", "uint16_t" -> (bytes.getShort(pos).toInt() and 0xffff).toDouble()
                "char", "int8_t", "bool" -> bytes.get(pos).toDouble()
                "uchar", "uint8_t" -> (bytes.get(pos).toInt() and 0xff).toDouble()
                "uint32_t" -> (bytes.getInt(pos).toLong() and 0xffffffffL).toDouble()
                "double" -> bytes.getDouble(pos)
                "int64_t", "uint64_t" -> bytes.getLong(pos).toDouble()
                else -> 0.0
            }
        }

        private fun readFully(input: InputStream, bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
            var pos = offset
            while (pos < offset + length) {
                val count = input.read(bytes, pos, offset + length - pos)
                if (count < 0) {
                    throw EOFException("Unexpected end of Blender file.")
                }
                pos += count
            }
        }

        /** Reads a number of bytes, without allocating much more than what's really there, in case the number is wrong. */
        private fun readBytes(input: InputStream, length: Int): ByteArray {
            var bytes = ByteArray(minOf(length, CHUNK_SIZE))
            readFully(input, bytes)
            while (bytes.size < length) {
                val start = bytes.size
                bytes = bytes.copyOf(minOf(length.toLong(), start * 4L).toInt())
                readFully(input, bytes, start, bytes.size - start)
            }
            return bytes
        }

        private fun skipFully(input: InputStream, length: Long) {
            val buffer = ByteArray(minOf(length, 0x10000L).toInt())
            var remaining = length
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
                if (count < 0) {
                    throw EOFException("Unexpected end of Blender file.")
                }
                remaining -= count
            }
        }
    }
}
