package org.nitri.opentopo.util

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/** Small deterministic stored ZIPs; duplicated in androidTest to exercise the platform reader. */
internal object Zip64Fixture {
    data class Archive(val bytes: ByteArray, val central: Int, val end64: Int, val locator: Int, val end: Int,
                       val locals: IntArray, val descriptors: IntArray)
    fun create(count: Int = 1, zip64: Boolean = true, forced: Boolean = false,
               payload: ByteArray = byteArrayOf(1, 2, 3),
               centralMask: Int = if (forced) 15 else 0,
               localMask: Int = if (forced) 3 else 0,
               descriptor: Boolean = false, descriptor64: Boolean = forced,
               descriptorSignature: Boolean = true, reverseDirectory: Boolean = false,
               deflated: Boolean = false): Archive {
        val out = ByteArrayOutputStream()
        fun n(value: Long, bytes: Int) { repeat(bytes) { out.write((value ushr (8 * it)).toInt() and 255) } }
        fun s(value: Int) = n(value.toLong(), 2)
        fun i(value: Long) = n(value, 4)
        fun q(value: Long) = n(value, 8)
        val offsets = IntArray(count)
        val descriptors = IntArray(count)
        val compressedSizes = IntArray(count)
        fun name(index: Int) = (if (index == 0) "2/1/1.png" else "README$index.txt").toByteArray()
        val crc = CRC32().apply { update(payload) }.value
        repeat(count) { index ->
            offsets[index] = out.size()
            val name = name(index)
            val size = if (index == 0) payload.size.toLong() else 0L
            val data = if (deflated) ByteArrayOutputStream().also { encoded ->
                val deflater = java.util.zip.Deflater(java.util.zip.Deflater.DEFAULT_COMPRESSION, true)
                try {
                    java.util.zip.DeflaterOutputStream(encoded, deflater).use {
                        if (index == 0) it.write(payload)
                    }
                } finally { deflater.end() }
            }.toByteArray() else if (index == 0) payload else byteArrayOf()
            compressedSizes[index] = data.size
            i(0x04034b50); s(if (localMask != 0) 45 else 20); s(if (descriptor) 8 else 0); s(if (deflated) 8 else 0); i(0)
            i(if (!descriptor && index == 0) crc else 0)
            val localSize = if (descriptor) 0L else size
            val localCompressed = if (descriptor) 0L else data.size.toLong()
            i(if (localMask and 2 != 0) 0xffffffffL else localCompressed); i(if (localMask and 1 != 0) 0xffffffffL else localSize)
            val extraSize = Integer.bitCount(localMask) * 8
            s(name.size); s(if (extraSize > 0) extraSize + 4 else 0); out.write(name)
            if (extraSize > 0) {
                s(1); s(extraSize)
                if (localMask and 1 != 0) q(localSize)
                if (localMask and 2 != 0) q(localCompressed)
            }
            out.write(data)
            descriptors[index] = out.size()
            if (descriptor) {
                if (descriptorSignature) i(0x08074b50)
                i(if (index == 0) crc else 0)
                n(data.size.toLong(), if (descriptor64) 8 else 4); n(size, if (descriptor64) 8 else 4)
            }
        }
        val central = out.size()
        repeat(count) { position ->
            val index = if (reverseDirectory) count - position - 1 else position
            val name = name(index)
            val size = if (index == 0) payload.size.toLong() else 0L
            i(0x02014b50); s(45); s(if (centralMask != 0) 45 else 20); s(if (descriptor) 8 else 0); s(if (deflated) 8 else 0); i(0)
            i(if (index == 0) crc else 0)
            i(if (centralMask and 2 != 0) 0xffffffffL else compressedSizes[index].toLong()); i(if (centralMask and 1 != 0) 0xffffffffL else size)
            val extraSize = Integer.bitCount(centralMask and 7) * 8 + (if (centralMask and 8 != 0) 4 else 0)
            s(name.size); s(if (extraSize > 0) extraSize + 4 else 0); s(0); s(if (centralMask and 8 != 0) 65535 else 0)
            s(0); i(0); i(if (centralMask and 4 != 0) 0xffffffffL else offsets[index].toLong())
            out.write(name)
            if (extraSize > 0) {
                s(1); s(extraSize)
                if (centralMask and 1 != 0) q(size)
                if (centralMask and 2 != 0) q(compressedSizes[index].toLong())
                if (centralMask and 4 != 0) q(offsets[index].toLong())
                if (centralMask and 8 != 0) i(0)
            }
        }
        val directorySize = out.size() - central
        val end64 = out.size()
        if (zip64) {
            i(0x06064b50); q(44); s(45); s(45); i(0); i(0)
            q(count.toLong()); q(count.toLong()); q(directorySize.toLong()); q(central.toLong())
        }
        val locator = out.size()
        if (zip64) { i(0x07064b50); i(0); q(end64.toLong()); i(1) }
        val end = out.size()
        i(0x06054b50); s(0); s(0)
        s(if (forced || count >= 65535) 65535 else count)
        s(if (forced || count >= 65535) 65535 else count)
        i(if (forced) 0xffffffffL else directorySize.toLong())
        i(if (forced) 0xffffffffL else central.toLong()); s(0)
        return Archive(out.toByteArray(), central, end64, locator, end, offsets, descriptors)
    }
}
