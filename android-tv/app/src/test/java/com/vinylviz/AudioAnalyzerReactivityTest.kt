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
            val m = analyzer.computeSnapshot().copy()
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

    @Test
    fun nativeDspLoaded() {
        assertTrue("Expected native C++ libvinylviz_dsp.so to be loaded in JVM tests", AudioAnalyzer.nativeLoaded)
    }

    @Test
    fun musicalBandCrossoverAccuracy() {
        fun testTone(freqHz: Double): AudioAnalyzer.FrameMetrics {
            val analyzer = AudioAnalyzer()
            analyzer.autoGainEnabled = false
            analyzer.gain = 1.0f
            val blk = ShortArray(block * 2)
            var last = AudioAnalyzer.FrameMetrics()
            for (h in 0 until 15) {
                for (i in 0 until block) {
                    val t = (h * block + i).toDouble() / sr
                    val v = (0.5 * sin(2.0 * PI * freqHz * t) * 32767.0).toInt().toShort()
                    blk[i * 2] = v
                    blk[i * 2 + 1] = v
                }
                analyzer.pushStereoPcm16(blk, block)
                last = analyzer.computeSnapshot().copy()
            }
            analyzer.destroy()
            return last
        }

        val sub = testTone(55.0)
        assertTrue("55 Hz should dominate subBass (${sub.subBass}) over high (${sub.high})", sub.subBass > 0.55f && sub.subBass > sub.high * 3f)

        val punch = testTone(140.0)
        assertTrue("140 Hz should activate punchBass (${punch.punchBass}) and bass (${punch.bass})", punch.punchBass > 0.55f && punch.bass > punch.high * 2f)

        val voxMid = testTone(2000.0)
        assertTrue("2 kHz should activate mid (${voxMid.mid}) over subBass (${voxMid.subBass}) and high (${voxMid.high})", voxMid.mid > 0.25f && voxMid.mid > voxMid.subBass * 2f && voxMid.mid > voxMid.high * 2f)

        val air = testTone(8000.0)
        assertTrue("8 kHz should dominate high (${air.high}) over bass (${air.bass})", air.high > 0.45f && air.high > air.bass * 3f)
    }

    @Test
    fun chordChangeHcdfDetection() {
        val durSec = 10.0
        val n = (durSec * sr).toInt()
        val pcm = ShortArray(n * 2)
        // C major (0..4s) -> F# major (4..7s) -> A minor (7..10s)
        val cMaj = doubleArrayOf(130.81, 164.81, 196.00, 261.63, 329.63)
        val fsMaj = doubleArrayOf(185.00, 233.08, 277.18, 369.99, 466.16)
        val aMin = doubleArrayOf(110.00, 164.81, 220.00, 261.63, 329.63)
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            val chord = when {
                t < 4.0 -> cMaj
                t < 7.0 -> fsMaj
                else -> aMin
            }
            var v = 0.0
            for (f in chord) v += 0.14 * sin(2.0 * PI * f * t)
            val s = (v * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2] = s
            pcm[i * 2 + 1] = s
        }
        val track = SynthTrack(pcm, emptyList(), emptyList(), emptyList(), 120.0)
        val trace = runAnalyzer(track, 1.0f)
        val steadyMax = trace.filter { it.first in 2.2..3.8 }.maxOf { it.second.chordChange }
        val shiftPeak = trace.filter { it.first in 4.0..5.0 }.maxOf { it.second.chordChange }
        assertTrue("Expected chordChange impulse at C->F# shift (peak=$shiftPeak vs steady=$steadyMax)", shiftPeak > 0.30f && shiftPeak > steadyMax * 2.0f)
    }

    @Test
    fun barOneDownbeatLockOnChordAndKick() {
        val durSec = 16.0
        val n = (durSec * sr).toInt()
        val l = DoubleArray(n)
        val r = DoubleArray(n)
        val beatDt = 0.5 // 120 BPM
        val rng = Random(7)
        val chords = arrayOf(
            doubleArrayOf(130.81, 196.00, 261.63, 329.63), // C
            doubleArrayOf(146.83, 220.00, 293.66, 349.23), // Dm
            doubleArrayOf(196.00, 246.94, 293.66, 392.00), // G
            doubleArrayOf(164.81, 246.94, 329.63, 392.00), // Em
        )
        for (bar in 0 until 8) {
            val barT = bar * 2.0 + 0.1
            val chord = chords[bar % 4]
            val cStart = (barT * sr).toInt()
            val cEnd = min(n, ((barT + 1.98) * sr).toInt())
            for (i in cStart until cEnd) {
                val t = i.toDouble() / sr
                var v = 0.0
                for (f in chord) v += 0.10 * sin(2.0 * PI * f * t)
                l[i] += v; r[i] += v
            }
            for (b in 0 until 4) {
                val t0 = barT + b * beatDt
                val i0 = (t0 * sr).toInt()
                if (b == 0 || b == 2) {
                    val amp = if (b == 0) 0.85 else 0.55
                    val m = min((0.24 * sr).toInt(), n - i0)
                    var ph = 0.0
                    for (k in 0 until m) {
                        val tt = k.toDouble() / sr
                        ph += 2.0 * PI * (48.0 + 95.0 * exp(-tt * 36.0)) / sr
                        val kv = amp * exp(-tt * 11.0) * sin(ph)
                        l[i0 + k] += kv; r[i0 + k] += kv
                    }
                } else {
                    val m = min((0.18 * sr).toInt(), n - i0)
                    for (k in 0 until m) {
                        val tt = k.toDouble() / sr
                        val sn = 0.28 * exp(-tt * 20.0) * sin(2.0 * PI * 200.0 * tt) +
                            0.32 * exp(-tt * 16.0) * (rng.nextDouble() * 2.0 - 1.0)
                        l[i0 + k] += sn; r[i0 + k] += sn
                    }
                }
            }
        }
        val pcm = ShortArray(n * 2)
        for (i in 0 until n) {
            pcm[i * 2] = (tanh(l[i]) * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2 + 1] = (tanh(r[i]) * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        val track = SynthTrack(pcm, emptyList(), emptyList(), emptyList(), 120.0)
        val trace = runAnalyzer(track, 1.4f)
        // After lock-in (bars 4..7), check downbeat peaks land near bar starts (t = 8.1, 10.1, 12.1, 14.1)
        val barStarts = listOf(8.1, 10.1, 12.1, 14.1)
        val hitsOnBar1 = barStarts.count { bt ->
            trace.any { (t, m) -> t in (bt - 0.14)..(bt + 0.14) && m.downbeat > 0.65f }
        }
        assertTrue("Expected Bar-1 downbeat lock on >= 3/4 bars, got $hitsOnBar1/4", hitsOnBar1 >= 3)
    }

    @Test
    fun electronicBreakdownToDropDetection() {
        val durSec = 10.0
        val n = (durSec * sr).toInt()
        val l = DoubleArray(n)
        val r = DoubleArray(n)
        // 0..3s: quiet atmospheric breakdown pad (no drums)
        // 3..9s: heavy 128 BPM electronic 4-on-floor kick drop
        for (i in 0 until n) {
            val t = i.toDouble() / sr
            l[i] += 0.15 * sin(2.0 * PI * 220.0 * t)
            r[i] += 0.15 * sin(2.0 * PI * 330.0 * t)
        }
        var tK = 3.2
        while (tK < 9.5) {
            val i0 = (tK * sr).toInt()
            val m = min((0.28 * sr).toInt(), n - i0)
            var ph = 0.0
            for (k in 0 until m) {
                val tt = k.toDouble() / sr
                ph += 2.0 * PI * (48.0 + 115.0 * exp(-tt * 34.0)) / sr
                val kv = 0.85 * exp(-tt * 9.5) * sin(ph)
                l[i0 + k] += kv; r[i0 + k] += kv
            }
            tK += 60.0 / 128.0
        }
        val pcm = ShortArray(n * 2)
        for (i in 0 until n) {
            pcm[i * 2] = (tanh(l[i]) * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
            pcm[i * 2 + 1] = (tanh(r[i]) * 32767.0).toInt().coerceIn(-32767, 32767).toShort()
        }
        val track = SynthTrack(pcm, emptyList(), emptyList(), emptyList(), 128.0)
        val trace = runAnalyzer(track, 1.4f)
        val dropPeak = trace.filter { it.first in 3.0..4.5 }.maxOf { it.second.sectionDrop }
        assertTrue("Expected sectionDrop impulse entering drop from breakdown, got $dropPeak", dropPeak > 0.65f)
    }

    @Test
    fun audioResamplerSmoothness() {
        fun checkRate(inRate: Int, outRate: Int, freq: Double) {
            val resampler = CubicStereoResampler()
            val chunkFrames = 512
            var inCursor = 0
            val outAll = ArrayList<Short>()
            for (c in 0 until 20) {
                val chunk = ShortArray(chunkFrames * 2)
                for (i in 0 until chunkFrames) {
                    val v = (0.6 * sin(2.0 * PI * freq * (inCursor + i) / inRate) * 32767.0).toInt().toShort()
                    chunk[i * 2] = v
                    chunk[i * 2 + 1] = v
                }
                inCursor += chunkFrames
                val (out, frames) = resampler.process(chunk, chunkFrames, inRate, outRate)
                assertTrue("Expected exact output sizing", out.size == frames * 2)
                for (i in 0 until frames) outAll.add(out[i * 2])
            }
            val expectedStepMax = 0.6 * 32767.0 * (2.0 * PI * freq / outRate) * 1.45
            var maxJump = 0
            for (i in 2 until outAll.size) {
                val jump = abs(outAll[i].toInt() - outAll[i - 1].toInt())
                if (jump > maxJump) maxJump = jump
            }
            assertTrue("Cubic resampler ($inRate->$outRate) boundary click (maxJump=$maxJump > $expectedStepMax)", maxJump < expectedStepMax)

            // Verify analytic sine accuracy across chunk boundaries (stream index starts at input frame -1.0 -> offset +1.0)
            val startIn = 100
            val checkN = min(4000, outAll.size - 200)
            var sqErr = 0.0
            for (k in 0 until checkN) {
                val outIdx = startIn + k
                val inPos = -1.0 + outIdx.toDouble() * inRate.toDouble() / outRate.toDouble()
                val expected = 0.6 * sin(2.0 * PI * freq * inPos / inRate)
                val actual = outAll[outIdx].toDouble() / 32767.0
                val diff = actual - expected
                sqErr += diff * diff
            }
            val rmsErr = sqrt(sqErr / checkN)
            assertTrue("Cubic resampler ($inRate->$outRate) RMS error too high: $rmsErr", rmsErr < 0.003)
        }
        checkRate(44100, 48000, 440.0)
        checkRate(96000, 48000, 1000.0)
    }

    @Test
    fun tripleBufferConcurrentReadWriteSafety() {
        val analyzer = AudioAnalyzer()
        val running = java.util.concurrent.atomic.AtomicBoolean(true)
        val err = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        val blk = ShortArray(block * 2)
        for (i in 0 until block) {
            val s = (0.5 * sin(2.0 * PI * 180.0 * i / sr) * 32767.0).toInt().toShort()
            blk[i * 2] = s
            blk[i * 2 + 1] = s
        }
        val writer = Thread {
            try {
                for (k in 0 until 200) {
                    analyzer.pushStereoPcm16(blk, block)
                    analyzer.computeSnapshot()
                }
            } catch (t: Throwable) {
                err.compareAndSet(null, t)
            } finally {
                running.set(false)
            }
        }
        val readers = (0 until 2).map {
            Thread {
                try {
                    val bands = FloatArray(64)
                    while (running.get()) {
                        val snap = analyzer.acquireSnapshot()
                        try {
                            val m = snap.metrics
                            if (m.bass.isNaN() || m.kick.isNaN() || m.vocalLevel.isNaN()) {
                                throw AssertionError("NaN metric observed under concurrent reads")
                            }
                            System.arraycopy(snap.bands64, 0, bands, 0, 64)
                        } finally {
                            analyzer.releaseSnapshot(snap)
                        }
                        analyzer.snapshot(bands)
                    }
                } catch (t: Throwable) {
                    err.compareAndSet(null, t)
                }
            }
        }
        writer.start()
        readers.forEach { it.start() }
        writer.join(5000)
        readers.forEach { it.join(5000) }
        analyzer.destroy()
        assertTrue("Concurrent DSP access failed: ${err.get()}", err.get() == null)
    }
}
