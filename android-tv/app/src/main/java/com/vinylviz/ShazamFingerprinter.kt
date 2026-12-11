package com.vinylviz

import android.util.Base64
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sin

/**
 * Pure-Kotlin implementation of the 16 kHz mono Shazam acoustic constellation signature
 * generator (2048-pt Hann STFT, 4 frequency bands 250-5500 Hz, TLV + CRC32 framing).
 */
object ShazamFingerprinter {
    private const val SAMPLE_RATE = 16000
    private const val FFT_N = 2048
    private const val HOP = 128
    private const val RING_HIST = 256
    private const val BINS = 1025
    private const val MAX_PEAKS = 255
    private const val HEADER_SIZE = 48
    private const val DATA_URI_PREFIX = "data:audio/vnd.shazam.sig;base64,"

    private val hannWindow = DoubleArray(FFT_N) { i ->
        0.5 * (1.0 - cos(2.0 * PI * (i + 1) / (FFT_N + 1)))
    }

    private val bitRev = IntArray(FFT_N).apply {
        var j = 0
        for (i in 1 until FFT_N) {
            var bit = FFT_N shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            this[i] = j
        }
    }

    private val cosTable = DoubleArray(FFT_N / 2) { i -> cos(-2.0 * PI * i / FFT_N) }
    private val sinTable = DoubleArray(FFT_N / 2) { i -> sin(-2.0 * PI * i / FFT_N) }

    private val neighborFreqOffsets = intArrayOf(-10, -7, -4, -3, 1, 2, 5, 8)
    private val neighborTimeOffsets = intArrayOf(
        -53, -45, 165, 172, 179, 186, 193, 200, 214, 221, 228, 235, 242, 249
    )

    private data class Peak(
        val fftPass: Int,
        val magnitude: Int,
        val correctedBin: Int,
    )

    fun generateSignature(pcm16kMono: ShortArray): Pair<String, Int>? {
        if (pcm16kMono.size < SAMPLE_RATE * 2) return null

        val sampleRing = DoubleArray(FFT_N)
        var sampleRingPos = 0

        val fftOutputs = Array(RING_HIST) { DoubleArray(BINS) { 1e-10 } }
        var fftPos = 0
        var fftWritten = 0

        val spreadOutputs = Array(RING_HIST) { DoubleArray(BINS) { 0.0 } }
        var spreadPos = 0
        var spreadWritten = 0

        val fftRe = DoubleArray(FFT_N)
        val fftIm = DoubleArray(FFT_N)
        val bands = Array(4) { ArrayList<Peak>(128) }
        var totalPeaks = 0
        var numSamples = 0

        var off = 0
        val maxSamples = minOf(pcm16kMono.size, SAMPLE_RATE * 6)
        while (off + HOP <= maxSamples && totalPeaks < MAX_PEAKS) {
            for (k in 0 until HOP) {
                sampleRing[sampleRingPos] = pcm16kMono[off + k].toDouble()
                sampleRingPos = (sampleRingPos + 1) and (FFT_N - 1)
            }
            numSamples += HOP
            off += HOP

            // Extract chronological 2048 samples multiplied by Hann window
            for (k in 0 until FFT_N) {
                val src = (sampleRingPos + k) and (FFT_N - 1)
                val rev = bitRev[k]
                fftRe[rev] = sampleRing[src] * hannWindow[k]
                fftIm[rev] = 0.0
            }

            fft2048(fftRe, fftIm)

            val magSpec = fftOutputs[fftPos]
            for (k in 0 until BINS) {
                val p = (fftRe[k] * fftRe[k] + fftIm[k] * fftIm[k]) / 131072.0
                magSpec[k] = if (p > 1e-10) p else 1e-10
            }
            fftPos = (fftPos + 1) and (RING_HIST - 1)
            fftWritten++

            // Frequency & time spreading
            val spread = DoubleArray(BINS)
            for (p in 0 until BINS) {
                var v = magSpec[p]
                if (p < BINS - 2) {
                    v = max(v, max(magSpec[p + 1], magSpec[p + 2]))
                }
                spread[p] = v
                var mv = v
                val backOffsets = intArrayOf(-1, -3, -6)
                for (bo in backOffsets) {
                    val idx = (spreadPos + bo + RING_HIST) and (RING_HIST - 1)
                    val prevArr = spreadOutputs[idx]
                    if (prevArr[p] > mv) mv = prevArr[p]
                    prevArr[p] = mv
                }
            }
            spreadOutputs[spreadPos] = spread
            spreadPos = (spreadPos + 1) and (RING_HIST - 1)
            spreadWritten++

            if (spreadWritten >= 46) {
                val fftMinus46 = fftOutputs[(fftPos - 46 + RING_HIST) and (RING_HIST - 1)]
                val fftMinus49 = spreadOutputs[(spreadPos - 49 + RING_HIST) and (RING_HIST - 1)]
                val fftNumber = spreadWritten - 46

                for (bin in 10 until 1015) {
                    val pVal = fftMinus46[bin]
                    if (pVal < (1.0 / 64.0) || pVal < fftMinus49[bin - 1]) continue

                    var maxNeigh = 0.0
                    for (no in neighborFreqOffsets) {
                        val v = fftMinus49[bin + no]
                        if (v > maxNeigh) maxNeigh = v
                    }
                    if (pVal <= maxNeigh) continue

                    var maxTime = maxNeigh
                    for (to in neighborTimeOffsets) {
                        val row = spreadOutputs[(spreadPos + to + RING_HIST * 2) and (RING_HIST - 1)]
                        val v = row[bin - 1]
                        if (v > maxTime) maxTime = v
                    }
                    if (pVal <= maxTime) continue

                    val mag = ln(max(1.0 / 64.0, pVal)) * 1477.3 + 6144.0
                    val magBefore = ln(max(1.0 / 64.0, fftMinus46[bin - 1])) * 1477.3 + 6144.0
                    val magAfter = ln(max(1.0 / 64.0, fftMinus46[bin + 1])) * 1477.3 + 6144.0

                    val v1 = 2.0 * mag - magBefore - magAfter
                    if (v1 <= 0.0) continue
                    val v2 = (magAfter - magBefore) * 32.0 / v1
                    val correctedBin = (bin * 64.0 + v2).toInt()
                    val freqHz = correctedBin * (SAMPLE_RATE.toDouble() / 2.0 / 1024.0 / 64.0)

                    val bandIdx = when {
                        freqHz < 250.0 -> -1
                        freqHz < 520.0 -> 0
                        freqHz < 1450.0 -> 1
                        freqHz < 3500.0 -> 2
                        freqHz <= 5500.0 -> 3
                        else -> -1
                    }
                    if (bandIdx >= 0) {
                        bands[bandIdx].add(Peak(fftNumber, mag.toInt().coerceIn(0, 65535), correctedBin.coerceIn(0, 65535)))
                        totalPeaks++
                    }
                }
            }
        }

        if (totalPeaks < 8) return null

        val contents = ByteArrayOutputStream()
        for (bandIdx in 0..3) {
            val list = bands[bandIdx]
            if (list.isEmpty()) continue
            val peakOut = ByteArrayOutputStream()
            var lastPass = 0
            for (pk in list) {
                if (pk.fftPass < lastPass) continue
                if (pk.fftPass - lastPass >= 255) {
                    peakOut.write(0xFF)
                    writeIntLE(peakOut, pk.fftPass)
                    lastPass = pk.fftPass
                }
                peakOut.write(pk.fftPass - lastPass)
                writeShortLE(peakOut, pk.magnitude)
                writeShortLE(peakOut, pk.correctedBin)
                lastPass = pk.fftPass
            }
            val pBytes = peakOut.toByteArray()
            writeIntLE(contents, 0x60030040 + bandIdx)
            writeIntLE(contents, pBytes.size)
            contents.write(pBytes)
            val pad = (4 - (pBytes.size and 3)) and 3
            for (z in 0 until pad) contents.write(0)
        }

        val contentsBytes = contents.toByteArray()
        val sizeMinusHeader = contentsBytes.size + 8
        val full = ByteBuffer.allocate(HEADER_SIZE + sizeMinusHeader).order(ByteOrder.LITTLE_ENDIAN)

        full.putInt(0xCAFE2580.toInt())
        full.putInt(0) // CRC32 placeholder
        full.putInt(sizeMinusHeader)
        full.putInt(0x94119C00.toInt())
        full.putInt(0); full.putInt(0); full.putInt(0) // void1
        full.putInt(3 shl 27) // 16000 Hz
        full.putInt(0); full.putInt(0) // void2
        full.putInt(numSamples + (SAMPLE_RATE * 0.24).toInt())
        full.putInt(0x007C0000)

        full.putInt(0x40000000)
        full.putInt(sizeMinusHeader)
        full.put(contentsBytes)

        val raw = full.array()
        val crc = CRC32()
        crc.update(raw, 8, raw.size - 8)
        ByteBuffer.wrap(raw, 4, 4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc.value.toInt())

        val b64 = Base64.encodeToString(raw, Base64.NO_WRAP)
        val sampleMs = (numSamples * 1000L / SAMPLE_RATE).toInt()
        return Pair(DATA_URI_PREFIX + b64, sampleMs)
    }

    private fun fft2048(re: DoubleArray, im: DoubleArray) {
        var halfSize = 1
        var step = FFT_N / 2
        while (halfSize < FFT_N) {
            val tableStep = step
            var i = 0
            while (i < FFT_N) {
                var k = 0
                var twIdx = 0
                while (k < halfSize) {
                    val c = cosTable[twIdx]
                    val s = sinTable[twIdx]
                    val even = i + k
                    val odd = even + halfSize
                    val tRe = re[odd] * c - im[odd] * s
                    val tIm = re[odd] * s + im[odd] * c
                    re[odd] = re[even] - tRe
                    im[odd] = im[even] - tIm
                    re[even] += tRe
                    im[even] += tIm
                    k++
                    twIdx += tableStep
                }
                i += halfSize shl 1
            }
            halfSize = halfSize shl 1
            step = step shr 1
        }
    }

    private fun writeIntLE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
        out.write((v shr 16) and 0xFF)
        out.write((v shr 24) and 0xFF)
    }

    private fun writeShortLE(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v shr 8) and 0xFF)
    }
}
