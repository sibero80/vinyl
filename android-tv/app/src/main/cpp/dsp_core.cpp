#include "dsp_core.hpp"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace vinylviz {

static constexpr double kPi = 3.14159265358979323846;

static inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

static inline float bandRmsDbNorm(const float* mags, int bLo, int bHi, float invNorm, float floorDb, float invDbRange) {
    if (bHi < bLo) return 0.0f;
    float sq = 0.0f;
    int cnt = 0;
    for (int b = bLo; b <= bHi; ++b) {
        const float m = mags[b] * invNorm;
        sq += m * m;
        ++cnt;
    }
    const float rms = std::sqrt(sq / static_cast<float>(cnt > 0 ? cnt : 1));
    const float db = 8.6858896f * std::log(rms + 1e-6f);
    return clampf((db - floorDb) * invDbRange, 0.0f, 1.0f);
}

DspCore::DspCore() {
    // Hann window
    for (int i = 0; i < kFftSize; ++i) {
        hann_[i] = static_cast<float>(0.5 * (1.0 - std::cos(2.0 * kPi * i / (kFftSize - 1))));
    }

    // Bit reversal indices
    int j = 0;
    for (int i = 0; i < kFftSize; ++i) {
        bitRev_[i] = j;
        int bit = kFftSize >> 1;
        while (bit > 0 && (j & bit) != 0) {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
    }

    // Radix-2 twiddle factors indexed by [half + k]
    for (int half = 1; half < kFftSize; half <<= 1) {
        const int len = half << 1;
        const double stepAng = -2.0 * kPi / static_cast<double>(len);
        for (int k = 0; k < half; ++k) {
            const double ang = stepAng * k;
            twiddleRe_[half + k] = static_cast<float>(std::cos(ang));
            twiddleIm_[half + k] = static_cast<float>(std::sin(ang));
        }
    }

    // Log-spaced FFT bin mapping (28 Hz .. 18 kHz) and octave tilt LUT
    const double binHz = static_cast<double>(kSampleRate) / static_cast<double>(kFftSize);
    const double fMin = 28.0;
    const double fMax = 18000.0;
    const double ratio = fMax / fMin;
    for (int x = 0; x < kTexWidth; ++x) {
        const double t = static_cast<double>(x) / static_cast<double>(kTexWidth - 1);
        const double freq = fMin * std::pow(ratio, t);
        const double fBin = freq / binHz;
        int b0 = static_cast<int>(std::floor(fBin));
        if (b0 < 1) b0 = 1;
        if (b0 > kSpecBins - 2) b0 = kSpecBins - 2;
        logBinStart_[x] = b0;
        logBinFrac_[x] = clampf(static_cast<float>(fBin - b0), 0.0f, 1.0f);
        octavesFromRef_[x] = static_cast<float>(std::log(freq / 250.0) / std::log(2.0));
    }
    for (int x = 0; x < kTexWidth; ++x) {
        if (x < kTexWidth - 1) {
            int nextEnd = logBinStart_[x + 1] - 1;
            if (nextEnd < logBinStart_[x]) nextEnd = logBinStart_[x];
            if (nextEnd > kSpecBins - 1) nextEnd = kSpecBins - 1;
            logBinEnd_[x] = nextEnd;
        } else {
            logBinEnd_[x] = logBinStart_[x];
        }
    }

    // Log-frequency salience bounds (~ +/- 3 semitones, clamped to at least +/- 2 and at most +/- 12 bins)
    const double semiRatio = std::pow(2.0, 3.0 / 12.0);
    for (int b = 0; b < kMedBins; ++b) {
        int bw = static_cast<int>(std::round(b * (semiRatio - 1.0)));
        if (bw < 2) bw = 2;
        if (bw > 12) bw = 12;
        int lo = b - bw;
        int hi = b + bw;
        if (lo < 1) lo = 1;
        if (hi > kMedBins - 1) hi = kMedBins - 1;
        salLo_[b] = lo;
        salHi_[b] = hi;
    }

    // Soft Gaussian octave-balanced chromagram weights (bins 2..256 -> 47 Hz .. 6 kHz)
    for (int b = 2; b <= 256; ++b) {
        const double freq = static_cast<double>(b) * binHz;
        const double midi = 69.0 + 12.0 * (std::log(freq / 440.0) / std::log(2.0));
        const double mFloor = std::floor(midi);
        const double frac = midi - mFloor;
        const int pc0 = ((static_cast<int>(mFloor) % 12) + 12) % 12;
        const int pc1 = (pc0 + 1) % 12;
        const double octWeight = 1.0 / std::sqrt(std::max(0.25, freq / 220.0));
        // Triangular-Gaussian split gives robustness to +/- 2% vinyl turntable pitch drift
        const double g0 = std::exp(-2.8 * frac * frac);
        const double g1 = std::exp(-2.8 * (1.0 - frac) * (1.0 - frac));
        const double norm = octWeight / (g0 + g1 + 1e-12);
        chromaPc0_[b] = pc0;
        chromaPc1_[b] = pc1;
        chromaW0_[b] = static_cast<float>(g0 * norm);
        chromaW1_[b] = static_cast<float>(g1 * norm);
    }

    // 28 Hz Butterworth 2nd-order HPF coefficients
    const double w0 = 2.0 * kPi * 28.0 / static_cast<double>(kSampleRate);
    const double cosW0 = std::cos(w0);
    const double sinW0 = std::sin(w0);
    const double alpha = sinW0 / (2.0 * 0.70710678);
    const double a0 = 1.0 + alpha;
    hpfB0_ = ((1.0 + cosW0) * 0.5) / a0;
    hpfB1_ = -(1.0 + cosW0) / a0;
    hpfB2_ = hpfB0_;
    hpfA1_ = (-2.0 * cosW0) / a0;
    hpfA2_ = (1.0 - alpha) / a0;

    // Warm start chroma/centroid state
    std::memset(tcFast_, 0, sizeof(tcFast_));
    std::memset(tcSlow_, 0, sizeof(tcSlow_));
    for (int i = 0; i < 4; ++i) barScore_[i] = 0.0f;
}

void DspCore::setParams(const DspParams& p) {
    params_ = p;
    rumbleFilterAtomic_.store(params_.rumbleFilterEnabled, std::memory_order_relaxed);
}

void DspCore::setParamsPacked(const float* p12) {
    if (!p12) return;
    params_.gain = p12[0];
    params_.autoGainEnabled = p12[1] > 0.5f;
    params_.trebleTilt = p12[2];
    params_.noiseFloorDb = p12[3];
    params_.gravityStrength = p12[4];
    params_.spatialSmooth = p12[5];
    params_.onsetSensitivity = p12[6];
    params_.audioTimeScale = p12[7];
    params_.scopeTriggerEnabled = p12[8] > 0.5f;
    params_.ambientIdleEnabled = p12[9] > 0.5f;
    params_.rumbleFilterEnabled = p12[10] > 0.5f;
    params_.softKneeEnabled = p12[11] > 0.5f;
    rumbleFilterAtomic_.store(params_.rumbleFilterEnabled, std::memory_order_relaxed);
}

void DspCore::pushStereoPcm16(const int16_t* interleavedPcm, int frameCount) {
    if (!interleavedPcm || frameCount <= 0) return;
    const bool useHpf = rumbleFilterAtomic_.load(std::memory_order_relaxed);
    std::lock_guard<std::mutex> inLock(inputMu_);
    int idx = writeIdx_;
    for (int i = 0; i < frameCount; ++i) {
        const double rawL = static_cast<double>(interleavedPcm[i * 2]) / 32768.0;
        const double rawR = static_cast<double>(interleavedPcm[i * 2 + 1]) / 32768.0;

        // Always tick HPF so toggling rumbleFilterEnabled is click-free
        const double yL = hpfB0_ * rawL + hpfB1_ * hpfX1L_ + hpfB2_ * hpfX2L_ - hpfA1_ * hpfY1L_ - hpfA2_ * hpfY2L_;
        hpfX2L_ = hpfX1L_;
        hpfX1L_ = rawL;
        hpfY2L_ = hpfY1L_;
        hpfY1L_ = yL;

        const double yR = hpfB0_ * rawR + hpfB1_ * hpfX1R_ + hpfB2_ * hpfX2R_ - hpfA1_ * hpfY1R_ - hpfA2_ * hpfY2R_;
        hpfX2R_ = hpfX1R_;
        hpfX1R_ = rawR;
        hpfY2R_ = hpfY1R_;
        hpfY1R_ = yR;

        ringL_[idx] = static_cast<float>(useHpf ? yL : rawL);
        ringR_[idx] = static_cast<float>(useHpf ? yR : rawR);
        idx = (idx + 1) & (kFftSize - 1);
    }
    writeIdx_ = idx;
    totalPushedFrames_ += frameCount;
}

void DspCore::fftRadix2(float* re, float* im) const {
    for (int len = 2; len <= kFftSize; len <<= 1) {
        const int half = len >> 1;
        for (int i = 0; i < kFftSize; i += len) {
            for (int k = 0; k < half; ++k) {
                const float wRe = twiddleRe_[half + k];
                const float wIm = twiddleIm_[half + k];
                const int idx1 = i + k;
                const int idx2 = idx1 + half;
                const float uRe = re[idx1];
                const float uIm = im[idx1];
                const float r2 = re[idx2];
                const float i2 = im[idx2];
                const float vRe = r2 * wRe - i2 * wIm;
                const float vIm = r2 * wIm + i2 * wRe;
                re[idx1] = uRe + vRe;
                im[idx1] = uIm + vIm;
                re[idx2] = uRe - vRe;
                im[idx2] = uIm - vIm;
            }
        }
    }
}

float DspCore::median15(const float* ringBase, int bin, float* s) {
    // ringBase points to flattened [kMedWin][kMedBins] array
    for (int r = 0; r < kMedWin; ++r) {
        s[r] = ringBase[r * kMedBins + bin];
    }
    std::nth_element(s, s + (kMedWin / 2), s + kMedWin);
    return s[kMedWin / 2];
}

void DspCore::computeTonalCentroid(const float c[12], float out6[6]) {
    float norm = 0.0f;
    for (int i = 0; i < 12; ++i) norm += c[i];
    if (norm < 1e-5f) {
        std::memset(out6, 0, sizeof(float) * 6);
        return;
    }
    const float inv = 1.0f / norm;
    // Harte's 6D tonal centroid: fifths (r1=1.0), minor thirds (r2=1.0), major thirds (r3=0.5)
    float s0 = 0.0f, s1 = 0.0f, s2 = 0.0f, s3 = 0.0f, s4 = 0.0f, s5 = 0.0f;
    for (int l = 0; l < 12; ++l) {
        const float w = c[l] * inv;
        const double a0 = (7.0 * kPi / 6.0) * l;
        const double a1 = (3.0 * kPi / 2.0) * l;
        const double a2 = (2.0 * kPi / 3.0) * l;
        s0 += w * static_cast<float>(std::sin(a0));
        s1 += w * static_cast<float>(std::cos(a0));
        s2 += w * static_cast<float>(std::sin(a1));
        s3 += w * static_cast<float>(std::cos(a1));
        s4 += w * 0.5f * static_cast<float>(std::sin(a2));
        s5 += w * 0.5f * static_cast<float>(std::cos(a2));
    }
    out6[0] = s0; out6[1] = s1;
    out6[2] = s2; out6[3] = s3;
    out6[4] = s4; out6[5] = s5;
}

void DspCore::computeSnapshot(
    uint8_t* outTex512x3,
    float* outBands64,
    float* outMetrics36,
    int64_t nowNs
) {
    const float wallDtSec = (lastSnapshotNs_ == 0)
        ? (1.0f / 60.0f)
        : clampf(static_cast<float>(nowNs - lastSnapshotNs_) / 1e9f, 0.004f, 0.05f);
    lastSnapshotNs_ = nowNs;

    // Copy unwrapped circular audio ring into linear working buffers under fine-grained inputMu_
    int64_t curFrames = 0;
    {
        std::lock_guard<std::mutex> inLock(inputMu_);
        const int start = writeIdx_;
        const int tail = kFftSize - start;
        std::memcpy(workL_, ringL_ + start, sizeof(float) * tail);
        std::memcpy(workR_, ringR_ + start, sizeof(float) * tail);
        if (start > 0) {
            std::memcpy(workL_ + tail, ringL_, sizeof(float) * start);
            std::memcpy(workR_ + tail, ringR_, sizeof(float) * start);
        }
        curFrames = totalPushedFrames_;
    }

    const int64_t rawDelta = (lastSnapFrames_ == 0) ? 0 : (curFrames - lastSnapFrames_);
    const int64_t deltaFrames = std::max<int64_t>(0, std::min<int64_t>(4800, rawDelta));
    lastSnapFrames_ = curFrames;
    const float dtSec = (deltaFrames > 0)
        ? clampf(static_cast<float>(deltaFrames) / kSampleRate, 0.004f, 0.05f)
        : wallDtSec;

    // True Stereo RMS (fixes hard-panned stereo under-reporting)
    float rawSqL = 0.0f;
    float rawSqR = 0.0f;
    for (int i = 0; i < kFftSize; ++i) {
        rawSqL += workL_[i] * workL_[i];
        rawSqR += workR_[i] * workR_[i];
    }
    const float rawRms = std::sqrt(0.5f * (rawSqL + rawSqR) / static_cast<float>(kFftSize));

    // Gated slow AGC
    constexpr float gateRms = 0.008f;
    constexpr float targetRms = 0.22f;
    if (!params_.autoGainEnabled) {
        agcMult_ += (1.0f - agcMult_) * std::min(1.0f, dtSec * 4.0f);
    } else if (rawRms > gateRms) {
        const float desired = clampf(targetRms / rawRms, 0.35f, 3.2f);
        const float tau = (desired < agcMult_) ? 0.45f : 3.5f;
        agcMult_ += (desired - agcMult_) * (1.0f - std::exp(-dtSec / tau));
    } else {
        agcMult_ += (1.0f - agcMult_) * (1.0f - std::exp(-dtSec / 8.0f));
    }

    // Vinyl side-end ambient idle envelope
    if (params_.ambientIdleEnabled) {
        if (rawRms <= 0.008f) {
            silenceSec_ = std::min(60.0f, silenceSec_ + dtSec);
        } else if (rawRms > 0.012f) {
            silenceSec_ = 0.0f;
        }
        const float targetIdle = (silenceSec_ > 8.0f) ? clampf((silenceSec_ - 8.0f) / 5.0f, 0.0f, 1.0f) : 0.0f;
        const float rate = (targetIdle > curIdleLevel_) ? (dtSec * 0.6f) : (dtSec * 3.5f);
        curIdleLevel_ += (targetIdle - curIdleLevel_) * std::min(1.0f, rate);
    } else {
        silenceSec_ = 0.0f;
        curIdleLevel_ += (0.0f - curIdleLevel_) * std::min(1.0f, dtSec * 4.0f);
    }

    const float effGain = clampf(params_.gain * agcMult_, 0.2f, 6.0f);

    // LPF-stabilized rising zero-crossing oscilloscope trigger (~260 Hz 1-pole LPF on trigger path only)
    int waveStart = kFftSize - kTexWidth;
    if (params_.scopeTriggerEnabled && rawRms > 0.01f) {
        bool armed = false;
        constexpr float hyst = -0.012f;
        constexpr float lpfAlpha = 0.033f; // ~258 Hz @ 48 kHz
        int bestStart = -1;
        float prevM = 0.5f * (workL_[512] + workR_[512]);
        for (int i = 513; i <= (kFftSize - kTexWidth); ++i) {
            const float rawM = 0.5f * (workL_[i] + workR_[i]);
            const float curM = prevM + lpfAlpha * (rawM - prevM);
            if (prevM <= hyst) armed = true;
            if (armed && prevM < 0.0f && curM >= 0.0f) {
                bestStart = i;
                armed = false;
            }
            prevM = curM;
        }
        if (bestStart >= 0) waveStart = bestStart;
    }

    for (int wIdx = 0; wIdx < kTexWidth; ++wIdx) {
        const float l = std::tanh(workL_[waveStart + wIdx] * effGain);
        const float r = std::tanh(workR_[waveStart + wIdx] * effGain);
        const int lv = static_cast<int>((l * 0.5f + 0.5f) * 255.0f);
        const int rv = static_cast<int>((r * 0.5f + 0.5f) * 255.0f);
        outTex512x3[kTexWidth + wIdx] = static_cast<uint8_t>(lv < 0 ? 0 : (lv > 255 ? 255 : lv));
        outTex512x3[kTexWidth * 2 + wIdx] = static_cast<uint8_t>(rv < 0 ? 0 : (rv > 255 ? 255 : rv));
    }

    // Single Complex Stereo FFT: pack L into Re and R into Im (2x faster than dual real FFTs!)
    const float dspScale = clampf(agcMult_, 0.35f, 3.6f);
    float sqSum = 0.0f, sqL = 0.0f, sqR = 0.0f, lrDot = 0.0f;
    float maxL = 0.0f, maxR = 0.0f;
    for (int i = 0; i < kFftSize; ++i) {
        const float rawL = workL_[i];
        const float rawR = workR_[i];
        const int rev = bitRev_[i];
        const float h = hann_[i];
        fftRe_[rev] = rawL * h;
        fftIm_[rev] = rawR * h;

        const float l = clampf(rawL * effGain, -1.0f, 1.0f);
        const float r = clampf(rawR * effGain, -1.0f, 1.0f);
        const float mVis = 0.5f * (l + r);
        sqSum += mVis * mVis;
        sqL += l * l;
        sqR += r * r;
        lrDot += l * r;
        maxL = std::max(maxL, std::fabs(l));
        maxR = std::max(maxR, std::fabs(r));
    }
    const float rms = std::sqrt(sqSum / static_cast<float>(kFftSize));

    fftRadix2(fftRe_, fftIm_);

    // Untangle Hermitian-symmetric complex spectra L[k], R[k] -> Mid, Side, Center-Pan Coherence Mask
    {
        // DC bin (k = 0)
        const float l0 = fftRe_[0];
        const float r0 = fftIm_[0];
        magL_[0] = std::fabs(l0) * dspScale;
        magR_[0] = std::fabs(r0) * dspScale;
        midMag_[0] = std::fabs(0.5f * (l0 + r0)) * dspScale;
        sideMag_[0] = std::fabs(0.5f * (l0 - r0)) * dspScale;
        centerMag_[0] = 0.0f;
    }
    for (int k = 1; k < kSpecBins; ++k) {
        const int nk = kFftSize - k;
        const float zRe = fftRe_[k];
        const float zIm = fftIm_[k];
        const float znRe = fftRe_[nk];
        const float znIm = fftIm_[nk];

        // L[k] = 0.5 * (Z[k] + conj(Z[N-k]))
        const float lRe = 0.5f * (zRe + znRe);
        const float lIm = 0.5f * (zIm - znIm);
        // R[k] = -0.5i * (Z[k] - conj(Z[N-k])) = 0.5 * ((zIm + znIm) + i*(znRe - zRe))
        const float rRe = 0.5f * (zIm + znIm);
        const float rIm = 0.5f * (znRe - zRe);

        const float mRe = 0.5f * (lRe + rRe);
        const float mIm = 0.5f * (lIm + rIm);
        const float sRe = 0.5f * (lRe - rRe);
        const float sIm = 0.5f * (lIm - rIm);

        const float lSq = lRe * lRe + lIm * lIm;
        const float rSq = rRe * rRe + rIm * rIm;
        const float mMag = std::sqrt(mRe * mRe + mIm * mIm) * dspScale;
        const float sMag = std::sqrt(sRe * sRe + sIm * sIm) * dspScale;
        magL_[k] = std::sqrt(lSq) * dspScale;
        magR_[k] = std::sqrt(rSq) * dspScale;
        midMag_[k] = mMag;
        sideMag_[k] = sMag;

        // Complex inter-channel coherence Wiener-like center mask (rejects phase-decorrelated stereo reverb/guitars)
        const float cross = 2.0f * (lRe * rRe + lIm * rIm);
        const float coh = clampf(cross / (lSq + rSq + 1e-12f), 0.0f, 1.0f);
        const float sideRatio = clampf(sMag / (mMag + 1e-6f), 0.0f, 1.0f);
        centerMag_[k] = mMag * coh * (1.0f - 0.55f * sideRatio);
    }

    // Clean pre-gain 5-band perceptual crossover energies (independent of user gain/tilt/soft-knee)
    const float preNorm = 1.0f / (static_cast<float>(kFftSize) * 0.25f);
    constexpr float bandFloorDb = -56.0f;
    constexpr float bandInvRange = 1.0f / 50.0f; // -56..-6 dB
    const float subBass = bandRmsDbNorm(midMag_, 1, 3, preNorm, bandFloorDb, bandInvRange);       // 23–82 Hz
    const float punchBass = bandRmsDbNorm(midMag_, 4, 11, preNorm, bandFloorDb, bandInvRange);    // 82–258 Hz
    const float lowMid = bandRmsDbNorm(midMag_, 11, 43, preNorm, bandFloorDb, bandInvRange);      // 258–1008 Hz
    const float presence = bandRmsDbNorm(midMag_, 43, 171, preNorm, bandFloorDb, bandInvRange);   // 1–4 kHz
    const float brilliance = bandRmsDbNorm(midMag_, 171, 683, preNorm, bandFloorDb, bandInvRange);// 4–16 kHz

    const float bVal = clampf(0.45f * subBass + 0.55f * punchBass, 0.0f, 1.0f);
    const float mVal = clampf(0.50f * lowMid + 0.50f * presence, 0.0f, 1.0f);
    const float hVal = clampf(brilliance, 0.0f, 1.0f);

    // Spectral centroid (180 Hz .. 4.8 kHz normalized 0..1) and flatness (93 Hz .. 9.4 kHz)
    float centW = 0.0f, centM = 0.0f;
    for (int b = 1; b <= 682; ++b) {
        const float m = midMag_[b];
        centW += static_cast<float>(b) * m;
        centM += m;
    }
    if (centM > 1e-4f) {
        const float cHz = (centW / centM) * (kSampleRate / static_cast<float>(kFftSize));
        const float rawC = clampf(
            static_cast<float>(std::log(clampf(cHz, 180.0f, 4800.0f) / 180.0f) / std::log(4800.0f / 180.0f)),
            0.0f, 1.0f
        );
        smoothCentroid_ += (rawC - smoothCentroid_) * (1.0f - std::exp(-dtSec / 0.6f));
    }
    float flatLogSum = 0.0f, flatLinSum = 0.0f;
    for (int b = 4; b <= 400; ++b) {
        const float v = midMag_[b] + 1e-4f;
        flatLogSum += std::log(v);
        flatLinSum += v;
    }
    const float flatN = 397.0f;
    const float rawFlat = clampf(std::exp(flatLogSum / flatN) / (flatLinSum / flatN), 0.0f, 1.0f);
    smoothFlatness_ += (rawFlat - smoothFlatness_) * (1.0f - std::exp(-dtSec / 0.25f));

    // Octave-balanced soft-Gaussian 12-note Chromagram (bins 2..256)
    std::memset(chromaRaw_, 0, sizeof(chromaRaw_));
    for (int b = 2; b <= 256; ++b) {
        const float m = midMag_[b];
        chromaRaw_[chromaPc0_[b]] += m * chromaW0_[b];
        chromaRaw_[chromaPc1_[b]] += m * chromaW1_[b];
    }
    float maxChroma = 1e-4f;
    for (int p = 0; p < 12; ++p) {
        if (chromaRaw_[p] > maxChroma) maxChroma = chromaRaw_[p];
    }
    const float chromaAlpha = 1.0f - std::exp(-dtSec / 0.30f);
    int bestPc = 0;
    float bestPcVal = -1.0f;
    double sinSum = 0.0, cosSum = 0.0;
    for (int p = 0; p < 12; ++p) {
        const float normC = clampf(chromaRaw_[p] / maxChroma, 0.0f, 1.0f);
        const float smC = chromaSmooth_[p] + (normC - chromaSmooth_[p]) * chromaAlpha;
        chromaSmooth_[p] = smC;
        if (smC > bestPcVal) {
            bestPcVal = smC;
            bestPc = p;
        }
        const double ang = (2.0 * kPi * p) / 12.0;
        sinSum += smC * std::sin(ang);
        cosSum += smC * std::cos(ang);
    }
    domPitch_ = bestPc;
    const float rawHue = static_cast<float>(std::fmod((std::atan2(sinSum, cosSum) / (2.0 * kPi)) + 1.0, 1.0));
    float hueDiff = rawHue - smoothChromaHue_;
    if (hueDiff > 0.5f) hueDiff -= 1.0f;
    if (hueDiff < -0.5f) hueDiff += 1.0f;
    smoothChromaHue_ = std::fmod(smoothChromaHue_ + hueDiff * (1.0f - std::exp(-dtSec / 0.7f)) + 1.0f, 1.0f);

    // HCDF (Harmonic Change Detection Function) in Harte's 6D Tonal Centroid space
    float tcNow[6];
    computeTonalCentroid(chromaSmooth_, tcNow);
    const float tcFastA = 1.0f - std::exp(-dtSec / 0.16f);
    const float tcSlowA = 1.0f - std::exp(-dtSec / 1.80f);
    float distSq = 0.0f;
    for (int d = 0; d < 6; ++d) {
        tcFast_[d] += (tcNow[d] - tcFast_[d]) * tcFastA;
        tcSlow_[d] += (tcNow[d] - tcSlow_[d]) * tcSlowA;
        const float diff = tcFast_[d] - tcSlow_[d];
        distSq += diff * diff;
    }
    const float hcdfRaw = (rawRms > 0.012f && curIdleLevel_ < 0.5f) ? std::sqrt(distSq) : 0.0f;
    avgHcdf_ += (hcdfRaw - avgHcdf_) * (1.0f - std::exp(-dtSec / 2.0f));
    const float hcdfPulse = (hcdfRaw > std::max(0.08f, avgHcdf_ * 1.35f))
        ? clampf((hcdfRaw - avgHcdf_ * 1.15f) * 5.5f, 0.0f, 1.0f)
        : 0.0f;
    curChordChange_ = std::max(curChordChange_ * std::exp(-dtSec * 4.5f), hcdfPulse);
    if (curChordChange_ < 0.02f) curChordChange_ = 0.0f;

    // Causal 15-frame (~160 ms) Median HPSS for bins [0..259], slow EMA for high bins [260..1023]
    std::memcpy(&midMedRing_[medWrite_][0], midMag_, sizeof(float) * kMedBins);
    std::memcpy(&centerMedRing_[medWrite_][0], centerMag_, sizeof(float) * kMedBins);
    medWrite_ = (medWrite_ + 1) % kMedWin;
    if (medFilled_ < kMedWin) medFilled_++;

    const float* midRingFlat = &midMedRing_[0][0];
    const float* ctrRingFlat = &centerMedRing_[0][0];
    const float hiEmaA = 1.0f - std::exp(-dtSec / 0.14f);
    for (int b = 0; b < kMedBins; ++b) {
        const float m = midMag_[b];
        const float cm = centerMag_[b];
        float medM = m;
        float medC = cm;
        if (medFilled_ >= 5) {
            // Fast 15-element median once filled; partial ring uses first medFilled_ rows
            if (medFilled_ == kMedWin) {
                medM = median15(midRingFlat, b, medScratch_);
                medC = median15(ctrRingFlat, b, medScratch_);
            } else {
                for (int r = 0; r < medFilled_; ++r) medScratch_[r] = midMedRing_[r][b];
                std::nth_element(medScratch_, medScratch_ + medFilled_ / 2, medScratch_ + medFilled_);
                medM = medScratch_[medFilled_ / 2];
                for (int r = 0; r < medFilled_; ++r) medScratch_[r] = centerMedRing_[r][b];
                std::nth_element(medScratch_, medScratch_ + medFilled_ / 2, medScratch_ + medFilled_);
                medC = medScratch_[medFilled_ / 2];
            }
        }
        harmMags_[b] = std::min(m, medM * 1.18f);
        percMags_[b] = std::max(0.0f, m - 0.80f * medM);
        centerHarm_[b] = std::min(cm, medC * 1.20f);
    }
    for (int b = kMedBins; b < kSpecBins; ++b) {
        const float m = midMag_[b];
        const float ema = highBinEma_[b] + (m - highBinEma_[b]) * hiEmaA;
        highBinEma_[b] = ema;
        harmMags_[b] = std::min(m, ema * 1.20f);
        percMags_[b] = std::max(0.0f, m - 0.80f * ema);
    }

    // Log-frequency (~ +/- 3 semitones) spectral salience
    harmCumSum_[0] = harmMags_[0];
    centerCumSum_[0] = centerHarm_[0];
    for (int b = 1; b < kMedBins; ++b) {
        harmCumSum_[b] = harmCumSum_[b - 1] + harmMags_[b];
        centerCumSum_[b] = centerCumSum_[b - 1] + centerHarm_[b];
    }
    for (int b = 5; b < kMedBins - 12; ++b) {
        const int lo = salLo_[b];
        const int hi = salHi_[b];
        const float cnt = static_cast<float>(hi - lo + 1);
        const float env = (harmCumSum_[hi] - (lo > 0 ? harmCumSum_[lo - 1] : 0.0f)) / cnt;
        salience_[b] = std::max(0.0f, harmMags_[b] - 1.38f * env);
        const float cEnv = (centerCumSum_[hi] - (lo > 0 ? centerCumSum_[lo - 1] : 0.0f)) / cnt;
        centerSal_[b] = std::max(0.0f, centerHarm_[b] - 1.32f * cEnv);
    }

    // 5-Harmonic Weighted Comb Melody F0 Tracker with Subharmonic Penalty
    int bestBin = 24;
    float bestWeighted = -1.0f;
    float bestRawHps = 0.0f;
    int bestVocBin = 14;
    float bestVocWeighted = -1.0f;
    float bestVocHps = 0.0f;
    static constexpr int kMaxSal = kMedBins - 13;
    for (int f = 5; f <= 82; ++f) {
        float hps = salience_[f];
        float vHps = centerSal_[f];
        const int h2 = f * 2;
        const int h3 = f * 3;
        const int h4 = f * 4;
        const int h5 = f * 5;
        if (h2 <= kMaxSal) { hps += 0.62f * salience_[h2]; vHps += 0.72f * centerSal_[h2]; }
        if (h3 <= kMaxSal) { hps += 0.38f * salience_[h3]; vHps += 0.50f * centerSal_[h3]; }
        if (h4 <= kMaxSal) { hps += 0.24f * salience_[h4]; vHps += 0.28f * centerSal_[h4]; }
        if (h5 <= kMaxSal) { hps += 0.16f * salience_[h5]; vHps += 0.18f * centerSal_[h5]; }

        // Subharmonic penalty prevents locking onto f/2 when fundamental itself is missing
        if (h2 <= kMaxSal && salience_[f] < 0.16f * salience_[h2]) hps *= 0.65f;
        if (h2 <= kMaxSal && centerSal_[f] < 0.14f * centerSal_[h2]) vHps *= 0.65f;

        hpsScores_[f] = hps;
        centerHps_[f] = vHps;

        const float freqBias = (f >= 13) ? (1.0f + 0.42f * (static_cast<float>(f - 13) / 65.0f)) : 0.72f;
        const float cont = (std::fabs(static_cast<float>(f) - prevMelBin_) <= 3.0f) ? 1.18f : 1.0f;
        const float weighted = hps * freqBias * cont;
        if (weighted > bestWeighted) {
            bestWeighted = weighted;
            bestBin = f;
            bestRawHps = hps;
        }

        const float vocBandWeight = (f >= 6 && f <= 28) ? 1.15f : ((f >= 29 && f <= 42) ? 0.95f : 0.45f);
        const float vWeighted = vHps * vocBandWeight * cont;
        if (vWeighted > bestVocWeighted) {
            bestVocWeighted = vWeighted;
            bestVocBin = f;
            bestVocHps = vHps;
        }
    }
    avgHps_ += (bestRawHps - avgHps_) * (1.0f - std::exp(-dtSec / 2.2f));
    peakHps_ = std::max(peakHps_ * std::exp(-dtSec / 6.0f), bestRawHps);

    // Complex Center-Masked Vocal Formant Gate (F1 250–900 Hz + F2 900–2800 Hz)
    float midVocE = 0.0f, sideVocE = 0.0f, f1CenterE = 0.0f, f2CenterE = 0.0f, f2SalSum = 0.0f;
    for (int b = 10; b <= 120; ++b) {
        midVocE += midMag_[b];
        sideVocE += sideMag_[b];
        const float cH = centerHarm_[b];
        if (b <= 38) f1CenterE += cH; else f2CenterE += cH;
        if (b >= 36) f2SalSum += centerSal_[b];
    }
    const float centerDom = clampf(std::max(0.0f, midVocE - 0.78f * sideVocE) / (midVocE + 0.5f * sideVocE + 1e-4f), 0.0f, 1.0f);
    const bool hasFormants = f2SalSum > 6.0f && f2CenterE > 0.15f * f1CenterE && f1CenterE > 20.0f;
    const float vocRawScore = (rawRms > 0.012f && hasFormants && bestVocHps > 10.0f)
        ? ((0.45f * bestVocHps + 0.55f * f2SalSum) * (0.25f + 0.75f * centerDom))
        : 0.0f;
    avgVocalScore_ += (vocRawScore - avgVocalScore_) * (1.0f - std::exp(-dtSec / 2.5f));
    const float rawVocal = (vocRawScore > 5.5f)
        ? clampf((vocRawScore / (std::max(12.0f, avgVocalScore_) + 7.5f)) * 0.85f, 0.0f, 1.0f)
        : 0.0f;
    const float vAlpha = (rawVocal > smoothVocalLevel_)
        ? (1.0f - std::exp(-dtSec / 0.045f))
        : (1.0f - std::exp(-dtSec / 0.22f));
    smoothVocalLevel_ += (rawVocal - smoothVocalLevel_) * vAlpha;
    vocalRefracSec_ = std::max(0.0f, vocalRefracSec_ - dtSec);
    float vHit = 0.0f;
    if (vocalRefracSec_ <= 0.0f && rawVocal > 0.30f && (rawVocal - prevRawVocal_) > 0.15f) {
        vocalRefracSec_ = 0.14f;
        vHit = clampf(0.55f + 0.45f * rawVocal, 0.0f, 1.0f);
    }
    prevRawVocal_ = rawVocal;
    curVocalOnset_ = std::max(curVocalOnset_ * std::exp(-dtSec * 10.0f), vHit);
    if (curVocalOnset_ < 0.02f) curVocalOnset_ = 0.0f;

    const int activeMelBin = (rawVocal > 0.30f) ? bestVocBin : bestBin;
    float melDelta = 0.0f;
    if (activeMelBin >= 6 && activeMelBin <= 81) {
        const float* scores = (rawVocal > 0.30f) ? centerHps_ : hpsScores_;
        const float lH = scores[activeMelBin - 1];
        const float cH = scores[activeMelBin];
        const float rH = scores[activeMelBin + 1];
        const float den = lH - 2.0f * cH + rH;
        if (std::fabs(den) > 1e-5f) {
            melDelta = clampf(0.5f * (lH - rH) / den, -0.5f, 0.5f);
        }
    }
    const float refinedMelBin = static_cast<float>(activeMelBin) + melDelta;
    const float melHz = clampf(refinedMelBin * (kSampleRate / static_cast<float>(kFftSize)), 115.0f, 1950.0f);
    const float rawMelPitch = clampf(
        static_cast<float>(std::log(clampf(melHz, 120.0f, 1600.0f) / 120.0f) / std::log(1600.0f / 120.0f)),
        0.0f, 1.0f
    );
    const float rawMelStrBase = (bestRawHps > 3.2f && bestRawHps > 0.24f * peakHps_ && rawRms > 0.012f)
        ? clampf((bestRawHps / (avgHps_ + 3.0f)) * 0.68f, 0.0f, 1.0f)
        : 0.0f;
    const float rawMelStr = std::max(rawMelStrBase, smoothVocalLevel_);

    melRefracSec_ = std::max(0.0f, melRefracSec_ - dtSec);
    float mHit = 0.0f;
    if (rawMelStr > 0.30f) {
        if (melRefracSec_ <= 0.0f && ((rawMelStr - prevRawMelStr_ > 0.18f) || std::fabs(rawMelPitch - lastLockedPitch_) > 0.048f)) {
            mHit = clampf(0.55f + 0.45f * rawMelStr, 0.0f, 1.0f);
            lastLockedPitch_ = rawMelPitch;
            melRefracSec_ = 0.16f;
        }
        prevMelBin_ = refinedMelBin;
        smoothMelPitch_ += (rawMelPitch - smoothMelPitch_) * (1.0f - std::exp(-dtSec * 24.0f));
    }
    prevRawMelStr_ = rawMelStr;
    const float strAlpha = (rawMelStr > smoothMelStrength_)
        ? (1.0f - std::exp(-dtSec * 20.0f))
        : (1.0f - std::exp(-dtSec * 5.0f));
    smoothMelStrength_ += (rawMelStr - smoothMelStrength_) * strAlpha;
    curMelOnset_ = std::max(curMelOnset_ * std::exp(-dtSec * 11.0f), mHit);
    if (curMelOnset_ < 0.02f) curMelOnset_ = 0.0f;

    // Melody contour velocity (normalized pitch change rate 0..1)
    const float rawVel = clampf(std::fabs(smoothMelPitch_ - prevMelPitchForVel_) / (dtSec * 2.2f), 0.0f, 1.0f) * smoothMelStrength_;
    prevMelPitchForVel_ = smoothMelPitch_;
    smoothMelVel_ += (rawVel - smoothMelVel_) * (1.0f - std::exp(-dtSec * 12.0f));

    // Harmonic-weighted stereo pan directly from complex FFT L/R magnitudes (eliminates Goertzel loop!)
    if (rawMelStr > 0.15f) {
        float panSum = 0.0f;
        float wSum = 0.0f;
        const float hWeights[3] = { 1.0f, 0.62f, 0.35f };
        for (int h = 1; h <= 3; ++h) {
            const int b = activeMelBin * h;
            if (b < 2 || b >= kSpecBins - 1) continue;
            const float w = hWeights[h - 1];
            const float aL = 0.25f * magL_[b - 1] + 0.50f * magL_[b] + 0.25f * magL_[b + 1];
            const float aR = 0.25f * magR_[b - 1] + 0.50f * magR_[b] + 0.25f * magR_[b + 1];
            panSum += w * ((aR - aL) / (aR + aL + 1e-4f));
            wSum += w;
        }
        const float rawPan = (wSum > 0.0f) ? clampf(panSum / wSum, -1.0f, 1.0f) : 0.0f;
        smoothMelPan_ += (rawPan - smoothMelPan_) * (1.0f - std::exp(-dtSec / 0.09f));
    } else {
        smoothMelPan_ *= std::exp(-dtSec * 3.0f);
    }

    // Map 1024 linear FFT bins -> 512 log-spaced display columns with pink tilt, dB floor, gravity & Monstercat smoothing
    const float dispGain = clampf(effGain / dspScale, 0.1f, 8.0f);
    const float invNorm = dispGain / (static_cast<float>(kFftSize) * 0.25f);
    const float floorDb = clampf(params_.noiseFloorDb, -70.0f, -35.0f);
    const float ceilDb = -6.0f;
    const float invDbRange = 1.0f / std::max(15.0f, ceilDb - floorDb);
    const float tiltDbPerOct = 3.0f * clampf(params_.trebleTilt, 0.0f, 2.0f);
    const float grav = clampf(params_.gravityStrength, 0.0f, 2.0f);
    const float riseBlend = std::min(1.0f, dtSec * 42.0f);
    const float expDecay = std::exp(-dtSec * 7.5f);

    for (int x = 0; x < kTexWidth; ++x) {
        const int b0 = logBinStart_[x];
        const int b1 = logBinEnd_[x];
        float mag;
        if (b1 <= b0) {
            const float m0 = midMag_[b0];
            const float m1 = midMag_[b0 + 1];
            mag = m0 + (m1 - m0) * logBinFrac_[x];
        } else {
            float maxM = 0.0f, sumM = 0.0f;
            int cnt = 0;
            for (int b = b0; b <= b1; ++b) {
                const float mv = midMag_[b];
                if (mv > maxM) maxM = mv;
                sumM += mv;
                ++cnt;
            }
            mag = 0.7f * maxM + 0.3f * (sumM / static_cast<float>(cnt));
        }

        const float normMag = mag * invNorm;
        const float db = 8.6858896f * std::log(normMag + 1e-6f);
        const float tiltedDb = db + octavesFromRef_[x] * tiltDbPerOct;
        const float targetVal = clampf((tiltedDb - floorDb) * invDbRange, 0.0f, 1.0f);

        const float prev = smoothSpec_[x];
        float next;
        if (targetVal >= prev) {
            fallVel_[x] = 0.0f;
            next = prev + (targetVal - prev) * riseBlend;
        } else if (grav <= 0.01f) {
            fallVel_[x] = 0.0f;
            next = targetVal + (prev - targetVal) * expDecay;
        } else {
            fallVel_[x] += (2.8f * grav) * dtSec;
            next = std::max(targetVal, prev - fallVel_[x] * dtSec - 0.18f * dtSec);
        }
        smoothSpec_[x] = clampf(next, 0.0f, 1.0f);
    }

    const float sm = clampf(params_.spatialSmooth, 0.0f, 1.0f);
    for (int x = 0; x < kTexWidth; ++x) {
        const float sM2 = smoothSpec_[std::max(0, x - 4)];
        const float sM1 = smoothSpec_[std::max(0, x - 2)];
        const float s0 = smoothSpec_[x];
        const float sP1 = smoothSpec_[std::min(kTexWidth - 1, x + 2)];
        const float sP2 = smoothSpec_[std::min(kTexWidth - 1, x + 4)];
        const float avg5 = (sM2 + 2.0f * sM1 + 4.0f * s0 + 2.0f * sP1 + sP2) * 0.1f;
        const float rawSm = clampf(s0 * (1.0f - sm) + avg5 * sm, 0.0f, 1.0f);
        const float out = params_.softKneeEnabled
            ? clampf(rawSm * 1.62f / (0.62f + rawSm), 0.0f, 1.0f)
            : rawSm;
        displaySpec_[x] = out;
        const int tv = static_cast<int>(out * 255.0f);
        outTex512x3[x] = static_cast<uint8_t>(tv < 0 ? 0 : (tv > 255 ? 255 : tv));
    }

    for (int i = 0; i < kBands64; ++i) {
        const int s0 = i * 8;
        float peak = 0.0f;
        for (int k = 0; k < 8; ++k) peak = std::max(peak, displaySpec_[s0 + k]);
        outBands64[i] = peak;
    }

    // Rock vs Electronic adaptive classifier (smooth 4s envelope, zero manual switching)
    midDensityEma_ += (lowMid - midDensityEma_) * (1.0f - std::exp(-dtSec / 1.5f));
    const float subRatio = subBass / (lowMid + 0.15f);
    const float rawElec = clampf(
        0.45f * clampf((subRatio - 0.55f) * 1.2f, 0.0f, 1.0f) +
        0.35f * clampf((bpmSharpness_ - 1.3f) * 0.7f, 0.0f, 1.0f) +
        0.20f * clampf((0.65f - midDensityEma_) * 1.6f, 0.0f, 1.0f),
        0.0f, 1.0f
    );
    electronicScore_ += (rawElec - electronicScore_) * (1.0f - std::exp(-dtSec / 4.0f));

    // Multi-frame lag SuperFlux (lag = 2 frames ~ 21.3 ms) on causal median HPSS percussive residual
    float* curLog = percLogHist_[percHistWrite_];
    for (int b = 0; b < kSpecBins; ++b) {
        curLog[b] = std::log(1.0f + percMags_[b] * 0.28f);
    }
    const int lag = (percHistFilled_ >= 2) ? 2 : (percHistFilled_ >= 1 ? 1 : 0);
    const float* refLog = percLogHist_[(percHistWrite_ - lag + kPercHistFrames) % kPercHistFrames];
    percHistWrite_ = (percHistWrite_ + 1) % kPercHistFrames;
    if (percHistFilled_ < kPercHistFrames) percHistFilled_++;

    float kickFluxSum = 0.0f, sBodySum = 0.0f, sWireSum = 0.0f, hiOnlySum = 0.0f, hihatFlux = 0.0f;
    int sWireActive = 0;
    for (int b = 1; b < kSpecBins - 1; ++b) {
        const float prevMax = std::max(refLog[b - 1], std::max(refLog[b], refLog[b + 1]));
        const float df = std::max(0.0f, curLog[b] - prevMax);
        switch (b) {
            case 1: kickFluxSum += 0.6f * df; break;
            case 2: kickFluxSum += 1.4f * df; break;
            case 3: kickFluxSum += 1.3f * df; break;
            case 4: kickFluxSum += 0.9f * df; break;
            case 5: kickFluxSum += 0.5f * df; break;
            case 6: kickFluxSum += 0.25f * df; break;
            default: break;
        }
        if (b >= 6 && b <= 18) sBodySum += df;
        if (b >= 65 && b <= 260) {
            sWireSum += df;
            if (df > 0.024f) sWireActive++;
        }
        if (b >= 280 && b <= 679) hiOnlySum += df;
        if (b >= 213 && b <= 682) hihatFlux += df;
    }
    const float kickFlux = kickFluxSum / 4.95f;
    const float sBody = sBodySum / 13.0f;
    const float sWireMean = sWireSum / 196.0f;
    const float sWireFrac = static_cast<float>(sWireActive) / 196.0f;
    const float hiOnly = hiOnlySum / 400.0f;
    // Adaptive rock/electronic snare wire fraction gate (dense rock=0.18, crisp electronic=0.24)
    const float wireGate = 0.18f + 0.06f * electronicScore_;
    const float snareFlux = (sWireFrac > wireGate && sWireMean > 0.38f * hiOnly)
        ? (std::sqrt(std::max(0.0f, sBody * sWireMean)) * (sWireFrac * 2.5f))
        : 0.0f;
    hihatFlux /= 470.0f;

    const float fluxAlpha = 1.0f - std::exp(-dtSec / 1.0f);
    const float pkDec = std::exp(-dtSec / 1.8f);
    avgKickFlux_ += (kickFlux - avgKickFlux_) * fluxAlpha;
    peakKickFlux_ = std::max(peakKickFlux_ * pkDec, kickFlux);
    avgSnareFlux_ += (snareFlux - avgSnareFlux_) * fluxAlpha;
    peakSnareFlux_ = std::max(peakSnareFlux_ * pkDec, snareFlux);
    avgHihatFlux_ += (hihatFlux - avgHihatFlux_) * fluxAlpha;

    kickRefracSec_ = std::max(0.0f, kickRefracSec_ - dtSec);
    snareRefracSec_ = std::max(0.0f, snareRefracSec_ - dtSec);

    const float sens = clampf(params_.onsetSensitivity, 0.4f, 2.0f);
    const float sensSqrt = std::sqrt(sens);
    const float kGate = clampf(1.70f / sens, 1.18f, 3.0f);
    const float kRatio = prevKickFlux_ / (avgKickFlux_ + 0.018f);
    const bool kIsPeak = (prevKickFlux_ >= prev2KickFlux_) && (prevKickFlux_ > kickFlux);
    float kHit = 0.0f;
    if (kickRefracSec_ <= 0.0f && kIsPeak && kRatio > kGate &&
        prevKickFlux_ > (0.042f / sens) && prevKickFlux_ > (0.28f / sensSqrt) * peakKickFlux_) {
        kickRefracSec_ = (estBpm_ > 135.0f && electronicScore_ > 0.55f) ? 0.16f : 0.18f;
        kHit = clampf(0.55f + (kRatio - kGate) * 0.38f * sens, 0.0f, 1.0f);
    }

    const float sGate = clampf(1.80f / sens, 1.22f, 3.2f);
    const float sRatio = prevSnareFlux_ / (avgSnareFlux_ + 0.007f);
    const bool sIsPeak = (prevSnareFlux_ >= prev2SnareFlux_) && (prevSnareFlux_ > snareFlux);
    float sHit = 0.0f;
    if (snareRefracSec_ <= 0.0f && sIsPeak && sRatio > sGate &&
        prevSnareFlux_ > (0.014f / sens) && prevSnareFlux_ > (0.32f / sensSqrt) * peakSnareFlux_) {
        snareRefracSec_ = 0.20f;
        sHit = clampf(0.55f + (sRatio - sGate) * 0.38f * sens, 0.0f, 1.0f);
    }

    prev2KickFlux_ = prevKickFlux_;
    prevKickFlux_ = kickFlux;
    prev2SnareFlux_ = prevSnareFlux_;
    prevSnareFlux_ = snareFlux;

    const float hRatio = hihatFlux / (avgHihatFlux_ + 0.0012f);
    const float hGate = clampf(1.42f / sens, 1.08f, 2.6f);
    const float hHit = (hRatio > hGate && hihatFlux > 0.0012f / sens)
        ? clampf((hRatio - hGate) * 0.55f * sens, 0.0f, 1.0f)
        : 0.0f;

    curKick_ = std::max(curKick_ * std::exp(-dtSec * 11.0f), kHit);
    if (curKick_ < 0.02f) curKick_ = 0.0f;
    curSnare_ = std::max(curSnare_ * std::exp(-dtSec * 13.0f), sHit);
    if (curSnare_ < 0.02f) curSnare_ = 0.0f;
    curHihat_ = std::max(curHihat_ * std::exp(-dtSec * 16.0f), hHit);
    if (curHihat_ < 0.02f) curHihat_ = 0.0f;

    // Sample-clocked 50 Hz OSS autocorrelation comb filter (fixed multi-tick peak decay & active-weight normalization)
    const float ossRaw = kickFlux * 1.8f + snareFlux * 2.6f + hihatFlux * 0.5f;
    avgOssRaw_ += (ossRaw - avgOssRaw_) * (1.0f - std::exp(-dtSec / 0.50f));
    const float ossClean = std::max(0.0f, ossRaw - avgOssRaw_);
    ossPeak_ = std::max(ossPeak_, ossClean);
    ossAccumFrames_ += deltaFrames;
    while (ossAccumFrames_ >= 960) {
        ossRing_[ossWrite_] = ossPeak_;
        ossWrite_ = (ossWrite_ + 1) & 255;
        ossFilled_ = std::min(256, ossFilled_ + 1);
        ossAccumFrames_ -= 960;
        ossPeak_ *= 0.5f; // decay instead of injecting hard zeros on stall catch-up
    }

    bpmEvalAccum_ += dtSec;
    if (bpmEvalAccum_ >= 0.25f) {
        bpmEvalAccum_ = 0.0f;
        if (ossFilled_ >= 110 && rawRms > 0.012f && curIdleLevel_ < 0.5f) {
            const int winN = std::min(220, ossFilled_);
            const int startIdx = (ossWrite_ - winN + 256) & 255;
            for (int i = 0; i < winN; ++i) {
                ossWork_[i] = ossRing_[(startIdx + i) & 255];
            }
            const int maxLag = std::min(184, winN - 16);
            for (int lagIdx = 16; lagIdx <= maxLag; ++lagIdx) {
                float sum = 0.0f;
                for (int t = lagIdx; t < winN; ++t) {
                    sum += ossWork_[t] * ossWork_[t - lagIdx];
                }
                acCorr_[lagIdx] = std::max(0.0f, sum / static_cast<float>(winN - lagIdx));
            }
            int bestLag = 25;
            float bestScore = -1.0f;
            float scoreSum = 0.0f;
            for (int lagIdx = 17; lagIdx <= 46; ++lagIdx) {
                float wSum = 1.0f;
                float acc = acCorr_[lagIdx];
                if (lagIdx * 2 <= maxLag) { acc += 0.75f * acCorr_[lagIdx * 2]; wSum += 0.75f; }
                if (lagIdx * 3 <= maxLag) { acc += 0.35f * acCorr_[lagIdx * 3]; wSum += 0.35f; }
                if (lagIdx * 4 <= maxLag) { acc += 0.65f * acCorr_[lagIdx * 4]; wSum += 0.65f; }
                const double bpmLag = 3000.0 / static_cast<double>(lagIdx);
                const float prior = static_cast<float>(std::exp(-0.5 * std::pow((bpmLag - 118.0) / 48.0, 2.0)));
                const float sc = (acc / wSum) * prior;
                scoreSum += sc;
                if (sc > bestScore) {
                    bestScore = sc;
                    bestLag = lagIdx;
                }
            }
            const float meanScore = scoreSum / 30.0f;
            bpmSharpness_ = (meanScore > 1e-6f) ? (bestScore / meanScore) : 0.0f;
            if (bestScore > 1e-5f && bestScore > 1.35f * meanScore) {
                const float sL = acCorr_[std::max(16, bestLag - 1)];
                const float sC = acCorr_[bestLag];
                const float sR = acCorr_[std::min(maxLag, bestLag + 1)];
                const float denom = sL - 2.0f * sC + sR;
                const float delta = (std::fabs(denom) > 1e-6f) ? clampf(0.5f * (sL - sR) / denom, -0.5f, 0.5f) : 0.0f;
                const float candBpm = clampf(3000.0f / (static_cast<float>(bestLag) + delta), 65.0f, 176.0f);
                if (estBpm_ <= 1.0f) {
                    estBpm_ = candBpm;
                    bpmCandHits_ = 0;
                } else if (std::fabs(candBpm - estBpm_) / estBpm_ <= 0.10f) {
                    estBpm_ = estBpm_ * 0.90f + candBpm * 0.10f;
                    bpmCandHits_ = 0;
                } else if (bpmCandHits_ == 0 || std::fabs(candBpm - bpmCandBpm_) / bpmCandBpm_ > 0.08f) {
                    bpmCandBpm_ = candBpm;
                    bpmCandHits_ = 1;
                } else {
                    bpmCandBpm_ = bpmCandBpm_ * 0.6f + candBpm * 0.4f;
                    bpmCandHits_++;
                    if (bpmCandHits_ >= 3) {
                        estBpm_ = bpmCandBpm_;
                        bpmCandHits_ = 0;
                    }
                }
            }
        }
    }

    // True Bar-1 Downbeat lock: handle wrap FIRST, then accumulate current frame's kick/snare/sub/HCDF cues
    // so an onset landing right on the wrap frame scores the beat it starts (not the beat that just ended).
    if (curIdleLevel_ > 0.5f) {
        estBpm_ = 0.0f;
        bpmCandHits_ = 0;
        ossFilled_ = 0;
        beatInBar_ = 0;
        barOneSlot_ = 0;
        curDownbeat_ = 0.0f;
        std::memset(barScore_, 0, sizeof(barScore_));
        beatPeakHcdf_ = beatPeakKick_ = beatPeakSnare_ = beatSubSum_ = 0.0f;
        nextBeatKick_ = nextBeatSnare_ = 0.0f;
        beatSubCount_ = 0;
    } else if (estBpm_ > 1.0f) {
        const float nextPhase = beatPhase_ + dtSec * (estBpm_ / 60.0f);
        if (nextPhase >= 1.0f) {
            // Score the beat that just finished for metrical Bar-1 strength (subBass + chord shift - snare backbeat)
            const float meanSub = (beatSubCount_ > 0) ? (beatSubSum_ / static_cast<float>(beatSubCount_)) : 0.0f;
            const float snareOnly = std::max(0.0f, beatPeakSnare_ - beatPeakKick_);
            const float accent = 0.50f * beatPeakHcdf_ + 0.55f * meanSub + 0.20f * beatPeakKick_ - 0.25f * snareOnly;
            barScore_[beatInBar_] = barScore_[beatInBar_] * 0.90f + accent;
            beatPeakHcdf_ = 0.0f;
            beatPeakKick_ = nextBeatKick_;
            beatPeakSnare_ = nextBeatSnare_;
            nextBeatKick_ = 0.0f;
            nextBeatSnare_ = 0.0f;
            beatSubSum_ = 0.0f;
            beatSubCount_ = 0;

            beatPhase_ = std::fmod(nextPhase, 1.0f);
            beatInBar_ = (beatInBar_ + 1) & 3;
            if (beatInBar_ == 0) {
                int bestSlot = barOneSlot_;
                float bestBarSc = barScore_[barOneSlot_];
                for (int s = 0; s < 4; ++s) {
                    if (barScore_[s] > bestBarSc * 1.15f && barScore_[s] > 0.22f) {
                        bestBarSc = barScore_[s];
                        bestSlot = s;
                    }
                }
                barOneSlot_ = bestSlot;
            }
            if (beatInBar_ == barOneSlot_) {
                curDownbeat_ = 1.0f;
            }
        } else {
            beatPhase_ = nextPhase;
        }
        if (kHit > 0.50f && (sHit < 0.45f || subBass > 0.48f)) {
            const float err = (beatPhase_ > 0.5f) ? (beatPhase_ - 1.0f) : beatPhase_;
            beatPhase_ = std::fmod((beatPhase_ - err * 0.32f) + 1.0f, 1.0f);
            if (beatInBar_ == barOneSlot_ && std::fabs(err) < 0.25f) {
                curDownbeat_ = std::max(curDownbeat_, kHit);
            }
        }
        // Early-pickup attribution: onsets arriving late (>0.72 phase) start the NEXT beat
        if (beatPhase_ > 0.72f) {
            nextBeatKick_ = std::max(nextBeatKick_, kHit);
            nextBeatSnare_ = std::max(nextBeatSnare_, sHit);
        } else {
            beatPeakKick_ = std::max(beatPeakKick_, kHit);
            beatPeakSnare_ = std::max(beatPeakSnare_, sHit);
        }
        if (beatPhase_ < 0.65f) {
            beatPeakHcdf_ = std::max(beatPeakHcdf_, hcdfRaw);
        }
        beatSubSum_ += subBass;
        beatSubCount_++;
    }
    curDownbeat_ *= std::exp(-dtSec * 6.5f);
    if (curDownbeat_ < 0.02f) curDownbeat_ = 0.0f;

    const float beatHit = std::max(curKick_, curSnare_ * 0.55f);
    beat_ = std::max(beat_ * std::exp(-dtSec * 10.0f), beatHit);

    // Verse vs Chorus Hype + Breakdown -> Drop Section Detector
    const float curE = rms + 0.35f * (bVal + mVal);
    shortEnergy_ += (curE - shortEnergy_) * (1.0f - std::exp(-dtSec / 1.8f));
    longEnergy_ += (curE - longEnergy_) * (1.0f - std::exp(-dtSec / 16.0f));
    const float hypeRatio = shortEnergy_ / (longEnergy_ + 0.04f);
    const float rawHype = clampf((hypeRatio - 0.85f) * 1.15f + beat_ * 0.18f, 0.0f, 1.0f);
    smoothHype_ += (rawHype - smoothHype_) * (1.0f - std::exp(-dtSec / 0.8f));

    const float percEnergy = 0.55f * curKick_ + 0.30f * curSnare_ + 0.15f * subBass;
    shortPercE_ += (percEnergy - shortPercE_) * (1.0f - std::exp(-dtSec / 0.45f));
    longPercE_ += (percEnergy - longPercE_) * (1.0f - std::exp(-dtSec / 12.0f));
    if (shortPercE_ < 0.16f && rawRms > 0.012f && curIdleLevel_ < 0.5f) {
        lowDensitySec_ = std::min(10.0f, lowDensitySec_ + dtSec);
    } else if (shortPercE_ > 0.28f) {
        // Keep lowDensitySec_ readable on the exact hit frame before decaying
    }
    dropRefracSec_ = std::max(0.0f, dropRefracSec_ - dtSec);
    float dropTrig = 0.0f;
    const bool strongEntry = (kHit > 0.55f && subBass > 0.38f);
    if (dropRefracSec_ <= 0.0f && curIdleLevel_ < 0.5f && strongEntry &&
        (lowDensitySec_ > 1.2f || (shortPercE_ > longPercE_ * 1.75f && hypeRatio > 1.25f))) {
        dropTrig = clampf(0.75f + 0.25f * subBass, 0.0f, 1.0f);
        dropRefracSec_ = 4.0f;
        lowDensitySec_ = 0.0f;
    } else if (shortPercE_ > 0.30f) {
        lowDensitySec_ = std::max(0.0f, lowDensitySec_ - dtSec * 2.5f);
    }
    curSectionDrop_ = std::max(curSectionDrop_ * std::exp(-dtSec * 2.2f), dropTrig);
    if (curSectionDrop_ < 0.02f) curSectionDrop_ = 0.0f;

    const float rmsLVal = clampf(std::sqrt(sqL / static_cast<float>(kFftSize)), 0.0f, 1.0f);
    const float rmsRVal = clampf(std::sqrt(sqR / static_cast<float>(kFftSize)), 0.0f, 1.0f);
    const float peakDecay = std::exp(-dtSec * 2.2f);
    holdPeakL_ = clampf(std::max(holdPeakL_ * peakDecay, maxL), 0.0f, 1.0f);
    holdPeakR_ = clampf(std::max(holdPeakR_ * peakDecay, maxR), 0.0f, 1.0f);
    const float corrVal = clampf(lrDot / std::sqrt(sqL * sqR + 1e-6f), -1.0f, 1.0f);

    if (outMetrics36) {
        outMetrics36[M_BASS] = bVal;
        outMetrics36[M_MID] = mVal;
        outMetrics36[M_HIGH] = hVal;
        outMetrics36[M_BEAT] = beat_;
        outMetrics36[M_RMS] = rms;
        outMetrics36[M_RMS_L] = rmsLVal;
        outMetrics36[M_RMS_R] = rmsRVal;
        outMetrics36[M_PEAK_L] = holdPeakL_;
        outMetrics36[M_PEAK_R] = holdPeakR_;
        outMetrics36[M_CORR] = corrVal;
        outMetrics36[M_KICK] = curKick_;
        outMetrics36[M_SNARE] = curSnare_;
        outMetrics36[M_HIHAT] = curHihat_;
        outMetrics36[M_CENTROID] = smoothCentroid_;
        outMetrics36[M_FLATNESS] = smoothFlatness_;
        outMetrics36[M_IDLE_LEVEL] = curIdleLevel_;
        outMetrics36[M_BPM] = estBpm_;
        outMetrics36[M_BEAT_PHASE] = beatPhase_;
        outMetrics36[M_HYPE] = smoothHype_;
        outMetrics36[M_CHROMA_HUE] = smoothChromaHue_;
        outMetrics36[M_DOM_PITCH] = static_cast<float>(domPitch_);
        outMetrics36[M_MEL_PITCH] = smoothMelPitch_;
        outMetrics36[M_MEL_STRENGTH] = smoothMelStrength_;
        outMetrics36[M_MEL_ONSET] = curMelOnset_;
        outMetrics36[M_MEL_PAN] = smoothMelPan_;
        outMetrics36[M_DOWNBEAT] = curDownbeat_;
        outMetrics36[M_VOCAL_LEVEL] = smoothVocalLevel_;
        outMetrics36[M_VOCAL_ONSET] = curVocalOnset_;
        outMetrics36[M_RAW_RMS] = rawRms;
        outMetrics36[M_AGC_MULT] = agcMult_;
        outMetrics36[M_SUB_BASS] = subBass;
        outMetrics36[M_CHORD_CHANGE] = curChordChange_;
        outMetrics36[M_SECTION_DROP] = curSectionDrop_;
        outMetrics36[M_MEL_VELOCITY] = smoothMelVel_;
        outMetrics36[M_ELECTRONIC_SCORE] = electronicScore_;
        outMetrics36[M_PUNCH_BASS] = punchBass;
    }
}

} // namespace vinylviz
