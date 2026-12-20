package com.vinylviz

import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh
import kotlin.random.Random

class AudioAnalyzerReactivityTest {

    private val sr = 48000
    private val block = 512

    private data class SynthTrack(
        val pcm: ShortArray,
        val kicks: List<Double>,
        val snares: List<Double>,
        val vocalIntervals: List<Pair<Double, Double>>,
        val bpm: Double,
    )

    private fun synthesizeTrack(kind: String, durSec: Double = 12.0): SynthTrack {
        val n = (durSec * sr).toInt()
        val l = DoubleArray(n)
        val r = DoubleArray(n)
        val kicks = ArrayList<Double>()
        val snares = ArrayList<Double>()
        val vocals = listOf(2.5 to 5.5, 7.5 to 10.5)
        val bpm = if (kind == "club") 128.0 else 120.0
        val beatDt = 60.0 / bpm
        val rng = Random(42)

        if (kind == "loud_rock") {
            // Dense panned stereo rhythm guitars + ride cymbal wash + continuous sub bass
            val freqs = doubleArrayOf(110.0, 165.0, 220.0, 330.0, 440.0, 660.0)
            var prevWash = 0.0
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                var gl = 0.0
                var gr = 0.0
                for (f in freqs) {
                    gl += 0.14 * sin(2.0 * PI * f * t)
                    gr += 0.14 * sin(2.0 * PI * (f * 1.007) * t + 1.1)
                }
                val wn = (rng.nextDouble() * 2.0 - 1.0) * 0.14
                val hi = wn - prevWash
                prevWash = wn
                val bassLine = 0.40 * sin(2.0 * PI * 65.4 * t)
                l[i] += gl + bassLine + hi
                r[i] += gr + bassLine - hi * 0.8
            }
        } else if (kind == "pop") {
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                l[i] += 0.18 * sin(2.0 * PI * 261.6 * t) + 0.12 * sin(2.0 * PI * 392.0 * t)
                r[i] += 0.18 * sin(2.0 * PI * 329.6 * t + 0.9) + 0.12 * sin(2.0 * PI * 523.2 * t)
            }
        } else if (kind == "club") {
            for (i in 0 until n) {
                val t = i.toDouble() / sr
                val pad = 0.16 * sin(2.0 * PI * 220.0 * t) + 0.10 * sin(2.0 * PI * 440.0 * t + 0.5)
                l[i] += pad
                r[i] += pad * 0.72
            }
        }

        val numBeats = (durSec / beatDt).toInt()
        for (b in 0 until numBeats) {
            val t0 = b * beatDt + 0.1
            val i0 = (t0 * sr).toInt()
            if (kind == "club" || b % 2 == 0) {
                kicks.add(t0)
                val m = min((0.24 * sr).toInt(), n - i0)
                var ph = 0.0
                for (k in 0 until m) {
                    val tt = k.toDouble() / sr
                    val f = 50.0 + 100.0 * exp(-tt * 36.0)
                    ph += 2.0 * PI * f / sr
                    val kv = 0.72 * exp(-tt * 11.5) * sin(ph)
                    l[i0 + k] += kv
                    r[i0 + k] += kv
                }
            }
            if (b % 2 == 1) {
                snares.add(t0)
                val m = min((0.18 * sr).toInt(), n - i0)
                for (k in 0 until m) {
                    val tt = k.toDouble() / sr
                    val sn = 0.30 * exp(-tt * 20.0) * sin(2.0 * PI * 200.0 * tt) +
                        0.34 * exp(-tt * 16.0) * (rng.nextDouble() * 2.0 - 1.0)
                    l[i0 + k] += sn
                    r[i0 + k] += sn
                }
            }
        }

        if (kind == "loud_rock" || kind == "pop") {
            val fBase = if (kind == "loud_rock") 165.0 else 420.0
            for ((vs, ve) in vocals) {
                val s0 = (vs * sr).toInt()
                val s1 = min(n, (ve * sr).toInt())
                var ph = 0.0
                for (i in s0 until s1) {
                    val tt = (i - s0).toDouble() / sr
                    val f = fBase * (1.0 + 0.03 * sin(2.0 * PI * 5.5 * tt) + 0.10 * sin(2.0 * PI * 0.8 * tt))
                    ph += 2.0 * PI * f / sr
                    val syl = 0.60 + 0.40 * sin(2.0 * PI * 3.5 * tt)
                    val vox = 0.44 * syl * (
                        sin(ph) + 0.75 * sin(2.0 * ph) + 0.65 * sin(3.0 * ph) +
                            0.45 * sin(4.0 * ph) + 0.35 * sin(6.0 * ph)
                        )
                    l[i] += vox
                    r[i] += vox
                }
            }
        }

        val drive = if (kind == "loud_rock") 1.85 else 1.05
        val pcm = ShortArray(n * 2)
        for (i in 0 until n) {
            val sl = tanh(l[i] * drive)
            val srV = tanh(r[i] * drive)
            pcm[i * 2] = (sl * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2 + 1] = (srV * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        return SynthTrack(pcm, kicks, snares, vocals, bpm)
    }

    private fun runAnalyzer(track: SynthTrack, userGain: Float): List<Pair<Double, AudioAnalyzer.FrameMetrics>> {
        val analyzer = AudioAnalyzer()
        analyzer.autoGainEnabled = true
        analyzer.gain = userGain
        val blk = ShortArray(block * 2)
        val hops = (track.pcm.size / 2) / block
        val out = ArrayList<Pair<Double, AudioAnalyzer.FrameMetrics>>(hops)
        for (h in 0 until hops) {
            System.arraycopy(track.pcm, h * block * 2, blk, 0, block * 2)
            analyzer.pushStereoPcm16(blk, block)
            val m = analyzer.computeSnapshot()
            out.add((h * block.toDouble() / sr) to m)
        }
        return out
    }

    private fun kickRecall(track: SynthTrack, trace: List<Pair<Double, AudioAnalyzer.FrameMetrics>>): Double {
        val targets = track.kicks.filter { it >= 1.5 && it <= 11.5 }
        val hits = targets.count { kt ->
            trace.any { (t, m) -> t in (kt - 0.06)..(kt + 0.09) && m.kick > 0.42f }
        }
        return hits.toDouble() / targets.size
    }

    private fun snareRecall(track: SynthTrack, trace: List<Pair<Double, AudioAnalyzer.FrameMetrics>>): Double {
        val targets = track.snares.filter { it >= 1.5 && it <= 11.5 }
        val hits = targets.count { st ->
            trace.any { (t, m) -> t in (st - 0.06)..(st + 0.09) && m.snare > 0.42f }
        }
        return hits.toDouble() / targets.size
    }

    @Test
    fun gainInvarianceZeroPreFftClipping() {
        val track = synthesizeTrack("loud_rock")
        val lowGain = runAnalyzer(track, 1.0f)
        val highGain = runAnalyzer(track, 4.0f)
        for (i in lowGain.indices) {
            val a = lowGain[i].second
            val b = highGain[i].second
            assertTrue("Kick differed at hop $i: ${a.kick} vs ${b.kick}", abs(a.kick - b.kick) < 0.02f)
            assertTrue("Snare differed at hop $i: ${a.snare} vs ${b.snare}", abs(a.snare - b.snare) < 0.02f)
            assertTrue("Vocal differed at hop $i: ${a.vocalLevel} vs ${b.vocalLevel}", abs(a.vocalLevel - b.vocalLevel) < 0.02f)
        }
    }

    @Test
    fun brickwallDenseRockBeatRecall() {
        val track = synthesizeTrack("loud_rock")
        val trace = runAnalyzer(track, 3.0f)
        val kRec = kickRecall(track, trace)
        val sRec = snareRecall(track, trace)
        assertTrue("Expected Kick recall >= 0.85 on loud rock, got $kRec", kRec >= 0.85)
        assertTrue("Expected Snare recall >= 0.85 on loud rock, got $sRec", sRec >= 0.85)
    }

    @Test
    fun stereoMidSideVocalSeparation() {
        for (kind in listOf("loud_rock", "pop")) {
            val track = synthesizeTrack(kind)
            val trace = runAnalyzer(track, 3.0f)
            val vOn = trace.filter { (t, _) ->
                t >= 1.5 && track.vocalIntervals.any { (s, e) -> t in (s + 0.25)..(e - 0.15) }
            }.map { it.second.vocalLevel }.average()
            val vOff = trace.filter { (t, _) ->
                t >= 1.5 && track.vocalIntervals.none { (s, e) -> t in (s - 0.10)..(e + 0.35) }
            }.map { it.second.vocalLevel }.average()
            assertTrue("$kind vocal mean too low: $vOn (off=$vOff)", vOn >= 0.32)
            assertTrue("$kind vocal separation too weak: on=$vOn vs off=$vOff", vOn >= 2.0 * max(0.05, vOff))
        }

        val club = synthesizeTrack("club")
        val clubTrace = runAnalyzer(club, 3.0f)
        val clubVoc = clubTrace.filter { it.first >= 1.5 }.map { it.second.vocalLevel }.average()
        assertTrue("Instrumental club triggered too much vocal: $clubVoc", clubVoc < 0.30)
    }

    @Test
    fun bpmLockAndDownbeatStability() {
        val pop = synthesizeTrack("pop", durSec = 12.0)
        val trace = runAnalyzer(pop, 1.4f)
        val tailBpms = trace.filter { it.first >= 7.0 }.map { it.second.bpm }
        val meanBpm = tailBpms.average()
        assertTrue("Expected ~120 BPM, got $meanBpm", abs(meanBpm - 120.0) <= 3.0)
        val spread = (tailBpms.maxOrNull() ?: 0f) - (tailBpms.minOrNull() ?: 0f)
        assertTrue("Expected low BPM jitter <= 2.5 BPM, got $spread", spread <= 2.5f)
        val hasDownbeat = trace.any { it.first >= 5.0 && it.second.downbeat > 0.7f }
        assertTrue("Expected downbeat trigger on pop beat clock", hasDownbeat)
    }

    @Test
    fun hihatPercussiveRecall() {
        val durSec = 8.0
        val n = (durSec * sr).toInt()
        val l = DoubleArray(n)
        val r = DoubleArray(n)
        val hats = ArrayList<Double>()
        val rng = Random(99)
        var prevN = 0.0
        // First 3.0s: steady broadband guitar/cymbal wash only (should NOT saturate hihat)
        // 3.5s..7.5s: crisp 8th-note closed hi-hats (high-passed >6 kHz bursts) over bass pulse
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            val wash = (rng.nextDouble() * 2.0 - 1.0) * 0.03
            val hpWash = wash - prevN
            prevN = wash
            val pad = 0.20 * sin(2.0 * PI * 110.0 * t) + 0.12 * sin(2.0 * PI * 330.0 * t)
            l[i] = pad + hpWash
            r[i] = pad - hpWash * 0.8
        }
        var tHat = 3.5
        val rngHat = Random(123)
        var prevH = 0.0
        var prevH2 = 0.0
        while (tHat < 7.5) {
            hats.add(tHat)
            val i0 = (tHat * sr).toInt()
            val m = min((0.045 * sr).toInt(), n - i0)
            for (k in 0 until m) {
                val tt = k.toDouble() / sr
                val wn = rngHat.nextDouble() * 2.0 - 1.0
                val hp1 = wn - prevH
                val hp2 = hp1 - prevH2
                prevH = wn
                prevH2 = hp1
                val hv = 0.22 * exp(-tt * 75.0) * hp2
                l[i0 + k] += hv * 1.05
                r[i0 + k] += hv * 0.85
            }
            tHat += 0.25
        }
        val pcm = ShortArray(n * 2)
        for (i in 0 until n) {
            pcm[i * 2] = (l[i] * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2 + 1] = (r[i] * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        val track = SynthTrack(pcm, emptyList(), emptyList(), emptyList(), 120.0)
        val trace = runAnalyzer(track, 1.8f)

        val washMean = trace.filter { it.first in 0.8..3.0 }.map { it.second.hihat }.average()
        assertTrue("Steady wash saturated hihat too much: $washMean", washMean < 0.30)

        val hits = hats.count { ht ->
            trace.any { (t, m) -> t in (ht - 0.04)..(ht + 0.08) && m.hihat > 0.25f }
        }
        val recall = hits.toDouble() / hats.size
        assertTrue("Expected Hi-Hat recall >= 0.75, got $recall ($hits/${hats.size})", recall >= 0.75)
    }
}
