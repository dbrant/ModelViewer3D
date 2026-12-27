package com.dmitrybrant.modelviewer.util

import java.io.EOFException
import java.io.IOException
import java.io.InputStream

/*
* Decompresses Zstandard data, which may consist of several frames. Dictionaries aren't supported,
* and checksums aren't verified.
*
* Info on the format: https://datatracker.ietf.org/doc/html/rfc8878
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
class ZstdInputStream(private val input: InputStream) : InputStream() {
    // Decompressed data: the window that matches may refer to, followed by the current block.
    private var window = ByteArray(0)
    private var windowSize = 0
    private var writePos = 0
    private var readPos = 0

    private var inFrame = false
    private var lastBlock = false
    private var hasChecksum = false
    private var finished = false

    private val block = ByteArray(MAX_BLOCK_SIZE)
    private var literals = ByteArray(MAX_BLOCK_SIZE)
    private var literalCount = 0

    // These are kept from one block to the next, which may reuse them.
    private val repeatOffsets = IntArray(3)
    private var huffman: HuffmanTable? = null
    private var literalLengthTable: FseTable? = null
    private var offsetTable: FseTable? = null
    private var matchLengthTable: FseTable? = null

    override fun read(): Int {
        val single = ByteArray(1)
        return if (read(single, 0, 1) < 0) -1 else single[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) {
            return 0
        }
        while (readPos == writePos) {
            if (finished || !decodeNext()) {
                return -1
            }
        }
        val count = minOf(len, writePos - readPos)
        System.arraycopy(window, readPos, b, off, count)
        readPos += count
        return count
    }

    override fun close() {
        input.close()
    }

    /** Decodes the next frame header or block, and returns false at the end of the data. */
    private fun decodeNext(): Boolean {
        if (!inFrame) {
            return readFrameHeader()
        }
        if (lastBlock) {
            if (hasChecksum) {
                readInput(4)
            }
            inFrame = false
            return true
        }
        val header = readLittleEndian(3).toInt()
        lastBlock = header and 1 != 0
        val size = header ushr 3
        if (size > MAX_BLOCK_SIZE) {
            throw corrupt()
        }
        makeRoom()
        when ((header shr 1) and 3) {
            BLOCK_RAW -> {
                readInput(size)
                System.arraycopy(block, 0, window, writePos, size)
                writePos += size
            }
            BLOCK_RLE -> {
                readInput(1)
                window.fill(block[0], writePos, writePos + size)
                writePos += size
            }
            BLOCK_COMPRESSED -> {
                readInput(size)
                decodeSequences(decodeLiterals(size), size)
            }
            else -> throw corrupt()
        }
        return true
    }

    private fun readFrameHeader(): Boolean {
        val first = input.read()
        if (first < 0) {
            finished = true
            return false
        }
        val magic = first.toLong() or (readLittleEndian(3) shl 8)
        if (magic and 0xfffffff0L == SKIPPABLE_MAGIC) {
            var remaining = readLittleEndian(4)
            while (remaining > 0) {
                val count = minOf(remaining, MAX_BLOCK_SIZE.toLong()).toInt()
                readInput(count)
                remaining -= count
            }
            return true
        }
        if (magic != FRAME_MAGIC) {
            throw IOException("Invalid Zstandard data.")
        }
        val descriptor = readLittleEndian(1).toInt()
        val singleSegment = descriptor and 0x20 != 0
        hasChecksum = descriptor and 4 != 0
        var size = 0L
        if (!singleSegment) {
            val b = readLittleEndian(1).toInt()
            val base = 1L shl (10 + (b shr 3))
            size = base + base / 8 * (b and 7)
        }
        if (readLittleEndian(intArrayOf(0, 1, 2, 4)[descriptor and 3]) != 0L) {
            throw IOException("Zstandard dictionaries are not supported.")
        }
        val contentSizeBytes = if (descriptor shr 6 == 0) (if (singleSegment) 1 else 0) else 1 shl (descriptor shr 6)
        val contentSize = readLittleEndian(contentSizeBytes) + (if (contentSizeBytes == 2) 256 else 0)
        if (singleSegment) {
            size = contentSize
        }
        if (size !in 0..MAX_WINDOW_SIZE) {
            throw IOException("Unsupported Zstandard window size: $size")
        }
        // All of the previous frame has been read by now, so its data can be overwritten.
        windowSize = size.toInt()
        writePos = 0
        readPos = 0
        // The extra space avoids having to move the window for every block.
        val capacity = windowSize + windowSize.coerceIn(MAX_BLOCK_SIZE, MAX_BLOCK_SIZE * 8)
        if (window.size < capacity) {
            window = ByteArray(capacity)
        }
        inFrame = true
        lastBlock = false
        repeatOffsets[0] = 1
        repeatOffsets[1] = 4
        repeatOffsets[2] = 8
        huffman = null
        literalLengthTable = null
        offsetTable = null
        matchLengthTable = null
        return true
    }

    /** Makes room for another block after the current data, by discarding data that's before the window. */
    private fun makeRoom() {
        if (writePos + MAX_BLOCK_SIZE <= window.size) {
            return
        }
        val keep = minOf(writePos, windowSize)
        System.arraycopy(window, writePos - keep, window, 0, keep)
        writePos = keep
        readPos = keep
    }

    /** Reads the literals of a compressed block, and returns the position after them. */
    private fun decodeLiterals(blockSize: Int): Int {
        if (blockSize < 1) {
            throw corrupt()
        }
        val b0 = byteAt(0)
        val type = b0 and 3
        val sizeFormat = (b0 shr 2) and 3
        if (type == LITERALS_RAW || type == LITERALS_RLE) {
            val headerSize = when (sizeFormat) { 1 -> 2; 3 -> 3; else -> 1 }
            val header = headerValue(headerSize, blockSize).toInt()
            literalCount = if (headerSize == 1) header shr 3 else header shr 4
            val dataSize = if (type == LITERALS_RAW) literalCount else 1
            if (literalCount > MAX_BLOCK_SIZE || headerSize + dataSize > blockSize) {
                throw corrupt()
            }
            if (type == LITERALS_RAW) {
                System.arraycopy(block, headerSize, literals, 0, literalCount)
            } else {
                literals.fill(block[headerSize], 0, literalCount)
            }
            return headerSize + dataSize
        }

        val headerSize = when (sizeFormat) { 2 -> 4; 3 -> 5; else -> 3 }
        val sizeBits = when (sizeFormat) { 2 -> 14; 3 -> 18; else -> 10 }
        val header = headerValue(headerSize, blockSize) shr 4
        literalCount = (header and ((1L shl sizeBits) - 1)).toInt()
        val compressedSize = ((header shr sizeBits) and ((1L shl sizeBits) - 1)).toInt()
        val end = headerSize + compressedSize
        if (literalCount > MAX_BLOCK_SIZE || end > blockSize) {
            throw corrupt()
        }
        var pos = headerSize
        if (type == LITERALS_COMPRESSED) {
            pos = readHuffmanTable(pos, end)
        }
        val table = huffman ?: throw corrupt()
        if (sizeFormat == 0) {
            table.decode(pos, end, 0, literalCount)
        } else {
            // There are four streams, and the sizes of the first three are given.
            if (pos + 6 > end) {
                throw corrupt()
            }
            val streamLength = (literalCount + 3) / 4
            var start = pos + 6
            for (i in 0 until 4) {
                val streamEnd = if (i < 3) start + Util.readShortLe(block, pos + i * 2) else end
                val outStart = i * streamLength
                val outEnd = if (i < 3) outStart + streamLength else literalCount
                if (streamEnd > end || outEnd > literalCount || outEnd < outStart) {
                    throw corrupt()
                }
                table.decode(start, streamEnd, outStart, outEnd)
                start = streamEnd
            }
        }
        return end
    }

    /** Reads the Huffman table of literals, and returns the position after it. */
    private fun readHuffmanTable(start: Int, end: Int): Int {
        if (start >= end) {
            throw corrupt()
        }
        val weights = IntArray(256)
        var count = 0
        val header = byteAt(start)
        val tableEnd: Int
        if (header >= 128) {
            count = header - 127
            tableEnd = start + 1 + (count + 1) / 2
            if (tableEnd > end) {
                throw corrupt()
            }
            for (i in 0 until count) {
                val b = byteAt(start + 1 + i / 2)
                weights[i] = if (i % 2 == 0) b shr 4 else b and 15
            }
        } else {
            tableEnd = start + 1 + header
            if (tableEnd > end) {
                throw corrupt()
            }
            // The weights are compressed with FSE, with two interleaved states.
            val reader = ForwardBits(start + 1, tableEnd)
            val table = readFseTable(reader, 6, 255)
            val bits = ReverseBits(reader.bytePosition(), tableEnd)
            var state1 = bits.read(table.log)
            var state2 = bits.read(table.log)
            while (true) {
                if (count > 253) {
                    throw corrupt()
                }
                weights[count++] = table.symbols[state1]
                if (bits.remaining < table.bits[state1]) {
                    weights[count++] = table.symbols[state2]
                    break
                }
                state1 = table.next(state1, bits)
                weights[count++] = table.symbols[state2]
                if (bits.remaining < table.bits[state2]) {
                    weights[count++] = table.symbols[state1]
                    break
                }
                state2 = table.next(state2, bits)
            }
        }

        // The weight of the last symbol isn't stored, since it completes the sum to a power of two.
        var sum = 0
        for (i in 0 until count) {
            if (weights[i] > MAX_HUFFMAN_BITS) {
                throw corrupt()
            }
            sum += if (weights[i] > 0) 1 shl (weights[i] - 1) else 0
        }
        if (sum == 0) {
            throw corrupt()
        }
        val maxBits = 32 - Integer.numberOfLeadingZeros(sum)
        val rest = (1 shl maxBits) - sum
        if (maxBits > MAX_HUFFMAN_BITS || Integer.bitCount(rest) != 1) {
            throw corrupt()
        }
        weights[count++] = Integer.numberOfTrailingZeros(rest) + 1
        huffman = HuffmanTable(weights, count, maxBits)
        return tableEnd
    }

    private fun decodeSequences(start: Int, end: Int) {
        var pos = start
        if (pos >= end) {
            throw corrupt()
        }
        var sequenceCount = byteAt(pos++)
        if (sequenceCount == 255) {
            if (pos + 2 > end) throw corrupt()
            sequenceCount = Util.readShortLe(block, pos) + 0x7f00
            pos += 2
        } else if (sequenceCount >= 128) {
            if (pos >= end) throw corrupt()
            sequenceCount = ((sequenceCount - 128) shl 8) + byteAt(pos++)
        }
        val blockEnd = writePos + MAX_BLOCK_SIZE
        var literalPos = 0
        if (sequenceCount > 0) {
            if (pos >= end) {
                throw corrupt()
            }
            val modes = byteAt(pos++)
            val reader = ForwardBits(pos, end)
            val llTable = sequenceTable(modes shr 6, reader, literalLengthTable, DEFAULT_LITERAL_LENGTHS, 9, 35)
            val ofTable = sequenceTable((modes shr 4) and 3, reader, offsetTable, DEFAULT_OFFSETS, 8, 31)
            val mlTable = sequenceTable((modes shr 2) and 3, reader, matchLengthTable, DEFAULT_MATCH_LENGTHS, 9, 52)
            literalLengthTable = llTable
            offsetTable = ofTable
            matchLengthTable = mlTable

            val bits = ReverseBits(reader.bytePosition(), end)
            var llState = bits.read(llTable.log)
            var ofState = bits.read(ofTable.log)
            var mlState = bits.read(mlTable.log)
            for (i in 0 until sequenceCount) {
                val offsetCode = ofTable.symbols[ofState]
                val llCode = llTable.symbols[llState]
                val mlCode = mlTable.symbols[mlState]
                // Offsets this large would be beyond the largest window.
                if (offsetCode > 28) {
                    throw corrupt()
                }
                val offsetValue = (1 shl offsetCode) + bits.read(offsetCode)
                val matchLength = MATCH_LENGTH_BASES[mlCode] + bits.read(MATCH_LENGTH_BITS[mlCode])
                val literalLength = LITERAL_LENGTH_BASES[llCode] + bits.read(LITERAL_LENGTH_BITS[llCode])
                if (i < sequenceCount - 1) {
                    llState = llTable.next(llState, bits)
                    mlState = mlTable.next(mlState, bits)
                    ofState = ofTable.next(ofState, bits)
                }
                if (bits.remaining < 0) {
                    throw corrupt()
                }
                val offset = resolveOffset(offsetValue, literalLength)

                if (literalPos + literalLength > literalCount || writePos + literalLength + matchLength > blockEnd) {
                    throw corrupt()
                }
                System.arraycopy(literals, literalPos, window, writePos, literalLength)
                literalPos += literalLength
                writePos += literalLength
                if (offset <= 0 || offset > writePos) {
                    throw corrupt()
                }
                copyMatch(offset, matchLength)
            }
        }
        val remaining = literalCount - literalPos
        if (writePos + remaining > blockEnd) {
            throw corrupt()
        }
        System.arraycopy(literals, literalPos, window, writePos, remaining)
        writePos += remaining
    }

    /** Converts the offset of a sequence, of which small values refer to recently used offsets, and remembers it. */
    private fun resolveOffset(value: Int, literalLength: Int): Int {
        if (value > 3) {
            repeatOffsets[2] = repeatOffsets[1]
            repeatOffsets[1] = repeatOffsets[0]
            repeatOffsets[0] = value - 3
            return value - 3
        }
        val index = if (literalLength == 0) value else value - 1
        val offset = if (index == 3) repeatOffsets[0] - 1 else repeatOffsets[index]
        if (index >= 2) {
            repeatOffsets[2] = repeatOffsets[1]
        }
        if (index >= 1) {
            repeatOffsets[1] = repeatOffsets[0]
            repeatOffsets[0] = offset
        }
        return offset
    }

    private fun copyMatch(offset: Int, length: Int) {
        val from = writePos - offset
        if (offset >= length) {
            System.arraycopy(window, from, window, writePos, length)
        } else {
            // The match overlaps its own output, which repeats.
            for (i in 0 until length) {
                window[writePos + i] = window[from + i]
            }
        }
        writePos += length
    }

    private fun sequenceTable(mode: Int, reader: ForwardBits, previous: FseTable?, default: FseTable, maxLog: Int, maxSymbol: Int): FseTable {
        return when (mode) {
            0 -> default
            1 -> {
                val symbol = reader.readByte()
                if (symbol > maxSymbol) {
                    throw corrupt()
                }
                FseTable(0, intArrayOf(symbol), IntArray(1), IntArray(1))
            }
            2 -> readFseTable(reader, maxLog, maxSymbol)
            else -> previous ?: throw corrupt()
        }
    }

    /** Reads a table of symbol probabilities, and leaves the reader at the byte after it. */
    private fun readFseTable(reader: ForwardBits, maxLog: Int, maxSymbol: Int): FseTable {
        val log = reader.read(4) + 5
        if (log > maxLog) {
            throw corrupt()
        }
        val counts = IntArray(maxSymbol + 1)
        var remaining = (1 shl log) + 1
        var symbol = 0
        while (remaining > 1) {
            if (symbol > maxSymbol) {
                throw corrupt()
            }
            // Values take one bit less if they're below a threshold, since not all values are possible.
            val bitCount = 32 - Integer.numberOfLeadingZeros(remaining)
            val threshold = (1 shl bitCount) - 1 - remaining
            var value = reader.read(bitCount - 1)
            if (value >= threshold) {
                value += reader.read(1) shl (bitCount - 1)
                if (value >= 1 shl (bitCount - 1)) {
                    value -= threshold
                }
            }
            // A probability of -1 stands for "less than 1".
            val count = value - 1
            counts[symbol++] = count
            remaining -= if (count < 0) 1 else count
            if (count == 0) {
                do {
                    val repeat = reader.read(2)
                    symbol += repeat
                } while (repeat == 3)
            }
        }
        if (remaining != 1) {
            throw corrupt()
        }
        reader.alignToByte()
        return FseTable.create(counts, log)
    }

    private fun byteAt(pos: Int) = block[pos].toInt() and 0xff

    private fun headerValue(size: Int, blockSize: Int): Long {
        if (size > blockSize) {
            throw corrupt()
        }
        var value = 0L
        for (i in 0 until size) {
            value = value or (byteAt(i).toLong() shl (i * 8))
        }
        return value
    }

    /** Reads bytes of the compressed data into the block buffer. */
    private fun readInput(count: Int) {
        var pos = 0
        while (pos < count) {
            val n = input.read(block, pos, count - pos)
            if (n < 0) {
                throw EOFException("Truncated Zstandard data.")
            }
            pos += n
        }
    }

    private fun readLittleEndian(count: Int): Long {
        readInput(count)
        var value = 0L
        for (i in 0 until count) {
            value = value or (byteAt(i).toLong() shl (i * 8))
        }
        return value
    }

    /** Reads bits of the block from its start towards its end, beginning with the lowest bit of each byte. */
    private inner class ForwardBits(start: Int, private val end: Int) {
        private var bitPos = start * 8

        fun read(count: Int): Int {
            var value = 0
            for (i in 0 until count) {
                if (bitPos shr 3 >= end) {
                    throw corrupt()
                }
                value = value or (((byteAt(bitPos shr 3) shr (bitPos and 7)) and 1) shl i)
                bitPos++
            }
            return value
        }

        fun readByte() = read(8)

        fun alignToByte() {
            bitPos = (bitPos + 7) and 7.inv()
        }

        fun bytePosition() = bitPos shr 3
    }

    /** Reads bits of the block from its end towards its start. The highest bit that's set in the last byte marks the end. */
    private inner class ReverseBits(private val start: Int, end: Int) {
        /** The number of bits that are left, which is negative if more were read (they're all zero). */
        var remaining: Int
            private set

        init {
            if (end <= start || block[end - 1].toInt() == 0) {
                throw corrupt()
            }
            remaining = (end - start) * 8 - (Integer.numberOfLeadingZeros(byteAt(end - 1)) - 24) - 1
        }

        fun read(count: Int): Int {
            val value = peek(count)
            remaining -= count
            return value
        }

        fun skip(count: Int) {
            remaining -= count
        }

        fun peek(count: Int): Int {
            if (count == 0) {
                return 0
            }
            var low = remaining - count
            if (low < 0) {
                return if (remaining <= 0) 0 else peek(remaining) shl -low
            }
            var value = 0L
            var shift = 0
            var pos = start + (low shr 3)
            low = low and 7
            while (shift < low + count) {
                value = value or (byteAt(pos++).toLong() shl shift)
                shift += 8
            }
            return ((value shr low) and ((1L shl count) - 1)).toInt()
        }
    }

    private inner class HuffmanTable(weights: IntArray, count: Int, private val maxBits: Int) {
        private val symbols = ByteArray(1 shl maxBits)
        private val lengths = ByteArray(1 shl maxBits)

        init {
            // Symbols are ordered by their weights, and then by their values.
            var pos = 0
            for (weight in 1..maxBits) {
                for (symbol in 0 until count) {
                    if (weights[symbol] == weight) {
                        val end = pos + (1 shl (weight - 1))
                        symbols.fill(symbol.toByte(), pos, end)
                        lengths.fill((maxBits + 1 - weight).toByte(), pos, end)
                        pos = end
                    }
                }
            }
        }

        fun decode(start: Int, end: Int, outStart: Int, outEnd: Int) {
            val bits = ReverseBits(start, end)
            for (i in outStart until outEnd) {
                val index = bits.peek(maxBits)
                literals[i] = symbols[index]
                bits.skip(lengths[index].toInt())
            }
            if (bits.remaining != 0) {
                throw corrupt()
            }
        }
    }

    private class FseTable(val log: Int, val symbols: IntArray, val bits: IntArray, private val bases: IntArray) {
        fun next(state: Int, reader: ReverseBits) = bases[state] + reader.read(bits[state])

        companion object {
            /** Creates a decoding table from the probabilities of symbols (with -1 for those that are less than 1). */
            fun create(counts: IntArray, log: Int): FseTable {
                val size = 1 shl log
                val symbols = IntArray(size)
                val next = IntArray(counts.size)
                var high = size - 1
                for (s in counts.indices) {
                    if (counts[s] == -1) {
                        symbols[high--] = s
                        next[s] = 1
                    } else {
                        next[s] = counts[s]
                    }
                }
                val step = (size shr 1) + (size shr 3) + 3
                var pos = 0
                for (s in counts.indices) {
                    for (i in 0 until counts[s]) {
                        symbols[pos] = s
                        do {
                            pos = (pos + step) and (size - 1)
                        } while (pos > high)
                    }
                }
                val bits = IntArray(size)
                val bases = IntArray(size)
                for (i in 0 until size) {
                    val n = next[symbols[i]]++
                    bits[i] = log - (31 - Integer.numberOfLeadingZeros(n))
                    bases[i] = (n shl bits[i]) - size
                }
                return FseTable(log, symbols, bits, bases)
            }
        }
    }

    companion object {
        const val FRAME_MAGIC = 0xfd2fb528L
        private const val SKIPPABLE_MAGIC = 0x184d2a50L
        private const val MAX_BLOCK_SIZE = 0x20000
        private const val MAX_WINDOW_SIZE = 0x8000000L
        private const val MAX_HUFFMAN_BITS = 11

        private const val BLOCK_RAW = 0
        private const val BLOCK_RLE = 1
        private const val BLOCK_COMPRESSED = 2
        private const val LITERALS_RAW = 0
        private const val LITERALS_RLE = 1
        private const val LITERALS_COMPRESSED = 2

        private val LITERAL_LENGTH_BASES = IntArray(16) { it } +
                intArrayOf(16, 18, 20, 22, 24, 28, 32, 40, 48, 64, 128, 256, 512, 1024, 2048, 4096, 8192, 16384, 32768, 65536)
        private val LITERAL_LENGTH_BITS = IntArray(16) +
                intArrayOf(1, 1, 1, 1, 2, 2, 3, 3, 4, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        private val MATCH_LENGTH_BASES = IntArray(32) { it + 3 } +
                intArrayOf(35, 37, 39, 41, 43, 47, 51, 59, 67, 83, 99, 131, 259, 515, 1027, 2051, 4099, 8195, 16387, 32771, 65539)
        private val MATCH_LENGTH_BITS = IntArray(32) +
                intArrayOf(1, 1, 1, 1, 2, 2, 3, 3, 4, 4, 5, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)

        private val DEFAULT_LITERAL_LENGTHS = FseTable.create(intArrayOf(4, 3, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 2, 1, 1, 1,
            2, 2, 2, 2, 2, 2, 2, 2, 2, 3, 2, 1, 1, 1, 1, 1, -1, -1, -1, -1), 6)
        private val DEFAULT_MATCH_LENGTHS = FseTable.create(intArrayOf(1, 4, 3, 2, 2, 2, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1, -1, -1), 6)
        private val DEFAULT_OFFSETS = FseTable.create(intArrayOf(1, 1, 1, 1, 1, 1, 2, 2, 2, 1, 1, 1, 1, 1, 1, 1,
            1, 1, 1, 1, 1, 1, 1, 1, -1, -1, -1, -1, -1), 5)

        private fun corrupt() = IOException("Corrupt Zstandard data.")
    }
}
