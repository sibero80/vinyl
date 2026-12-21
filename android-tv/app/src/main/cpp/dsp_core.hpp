#pragma once

#include <atomic>
#include <cstdint>
#include <mutex>

namespace vinylviz {

static constexpr int kTexWidth = 512;
static constexpr int kTexHeight = 3;
static constexpr int kFftSize = 2048;
static constexpr int kSpecBins = kFftSize / 2;
static constexpr int kBands64 = 64;
static constexpr int kMetricsCount = 36;
static constexpr float kSampleRate = 48000.0f;

static constexpr int kMedWin = 15;
static constexpr int kMedBins = 260;
static constexpr int kPercHistFrames = 4;

struct DspParams {
    float gain = 1.4f;
    bool autoGainEnabled = true;
    float trebleTilt = 1.0f;
    float noiseFloorDb = -55.0f;
    float gravityStrength = 1.0f;
    float spatialSmooth = 0.35f;
    float onsetSensitivity = 1.0f;
    float audioTimeScale = 1.0f;
    bool scopeTriggerEnabled = true;
    bool ambientIdleEnabled = true;
    bool rumbleFilterEnabled = true;
    bool softKneeEnabled = true;
};

// Metric float array indices (matches AudioAnalyzer.kt)
enum MetricIndex : int {
    M_BASS = 0,
    M_MID = 1,
    M_HIGH = 2,
    M_BEAT = 3,
    M_RMS = 4,
    M_RMS_L = 5,
    M_RMS_R = 6,
    M_PEAK_L = 7,
    M_PEAK_R = 8,
    M_CORR = 9,
    M_KICK = 10,
    M_SNARE = 11,
    M_HIHAT = 12,
    M_CENTROID = 13,
    M_FLATNESS = 14,
    M_IDLE_LEVEL = 15,
    M_BPM = 16,
    M_BEAT_PHASE = 17,
    M_HYPE = 18,
    M_CHROMA_HUE = 19,
    M_DOM_PITCH = 20,
    M_MEL_PITCH = 21,
    M_MEL_STRENGTH = 22,
    M_MEL_ONSET = 23,
    M_MEL_PAN = 24,
    M_DOWNBEAT = 25,
    M_VOCAL_LEVEL = 26,
    M_VOCAL_ONSET = 27,
    M_RAW_RMS = 28,
    M_AGC_MULT = 29,
    M_SUB_BASS = 30,
    M_CHORD_CHANGE = 31,
    M_SECTION_DROP = 32,
    M_MEL_VELOCITY = 33,
    M_ELECTRONIC_SCORE = 34,
    M_PUNCH_BASS = 35,
};

class DspCore {
public:
    DspCore();

    void setParams(const DspParams& p);
    void setParamsPacked(const float* p12);
    void pushStereoPcm16(const int16_t* interleavedPcm, int frameCount);
    void computeSnapshot(
        uint8_t* outTex512x3,
        float* outBands64,
        float* outMetrics36,
        int64_t nowNs
    );

private:
    void fftRadix2(float* re, float* im) const;
    static float median15(const float* ringRowBase, int bin, float* scratch15);
    static void computeTonalCentroid(const float chroma[12], float out6[6]);

    // Thread-safe input ring (protected by inputMu_, never blocks on computeMu)
    std::mutex inputMu_;
    std::atomic<bool> rumbleFilterAtomic_{true};
    float ringL_[kFftSize]{};
    float ringR_[kFftSize]{};
    int writeIdx_ = 0;
    int64_t totalPushedFrames_ = 0;

    // 28 Hz Butterworth 2nd-order HPF state
    double hpfB0_ = 0.0, hpfB1_ = 0.0, hpfB2_ = 0.0, hpfA1_ = 0.0, hpfA2_ = 0.0;
    double hpfX1L_ = 0.0, hpfX2L_ = 0.0, hpfY1L_ = 0.0, hpfY2L_ = 0.0;
    double hpfX1R_ = 0.0, hpfX2R_ = 0.0, hpfY1R_ = 0.0, hpfY2R_ = 0.0;

    // Tunable params
    DspParams params_{};

    // Precomputed LUTs
    float hann_[kFftSize]{};
    int bitRev_[kFftSize]{};
    float twiddleRe_[kFftSize]{};
    float twiddleIm_[kFftSize]{};
    int logBinStart_[kTexWidth]{};
    int logBinEnd_[kTexWidth]{};
    float logBinFrac_[kTexWidth]{};
    float octavesFromRef_[kTexWidth]{};
    int salLo_[kMedBins]{};
    int salHi_[kMedBins]{};

    // Soft Gaussian chromagram weights per bin (2..256)
    int chromaPc0_[257]{};
    int chromaPc1_[257]{};
    float chromaW0_[257]{};
    float chromaW1_[257]{};

    // Working buffers (zero heap allocation in hot loop)
    float workL_[kFftSize]{};
    float workR_[kFftSize]{};
    float fftRe_[kFftSize]{};
    float fftIm_[kFftSize]{};

    float midMag_[kSpecBins]{};
    float sideMag_[kSpecBins]{};
    float magL_[kSpecBins]{};
    float magR_[kSpecBins]{};
    float centerMag_[kSpecBins]{};

    // Causal 15-frame median HPSS rings for low/mid bins [0..259]
    float midMedRing_[kMedWin][kMedBins]{};
    float centerMedRing_[kMedWin][kMedBins]{};
    int medWrite_ = 0;
    int medFilled_ = 0;
    float medScratch_[kMedWin]{};

    // Slow EMA fallback for high bins [260..1023]
    float highBinEma_[kSpecBins]{};
    float harmMags_[kSpecBins]{};
    float percMags_[kSpecBins]{};
    float centerHarm_[kSpecBins]{};
    float harmCumSum_[kMedBins + 8]{};
    float centerCumSum_[kMedBins + 8]{};
    float salience_[kMedBins]{};
    float centerSal_[kMedBins]{};
    float hpsScores_[90]{};
    float centerHps_[90]{};

    // Multi-frame lag SuperFlux history ring
    float percLogHist_[kPercHistFrames][kSpecBins]{};
    int percHistWrite_ = 0;
    int percHistFilled_ = 0;

    // Chromagram & HCDF tonal centroid
    float chromaRaw_[12]{};
    float chromaSmooth_[12]{};
    float tcFast_[6]{};
    float tcSlow_[6]{};
    float avgHcdf_ = 0.05f;
    float curChordChange_ = 0.0f;

    // OSS & BPM autocorrelation
    float ossRing_[256]{};
    float ossWork_[220]{};
    float acCorr_[188]{};
    int ossWrite_ = 0;
    int ossFilled_ = 0;
    int64_t ossAccumFrames_ = 0;
    float ossPeak_ = 0.0f;
    float avgOssRaw_ = 0.0f;
    float bpmEvalAccum_ = 0.0f;
    float estBpm_ = 0.0f;
    float bpmCandBpm_ = 0.0f;
    int bpmCandHits_ = 0;
    float beatPhase_ = 0.0f;
    int beatInBar_ = 0;
    int barOneSlot_ = 0;
    float barScore_[4]{};
    float beatPeakHcdf_ = 0.0f;
    float beatPeakKick_ = 0.0f;
    float beatPeakSnare_ = 0.0f;
    float nextBeatKick_ = 0.0f;
    float nextBeatSnare_ = 0.0f;
    float beatSubSum_ = 0.0f;
    int beatSubCount_ = 0;
    float curDownbeat_ = 0.0f;
    float bpmSharpness_ = 0.0f;

    // Display spectrum smoothing & gravity
    float smoothSpec_[kTexWidth]{};
    float fallVel_[kTexWidth]{};
    float displaySpec_[kTexWidth]{};

    // Envelopes & trackers
    float agcMult_ = 1.0f;
    int64_t lastSnapshotNs_ = 0;
    int64_t lastSnapFrames_ = 0;
    float silenceSec_ = 0.0f;
    float curIdleLevel_ = 0.0f;
    float smoothCentroid_ = 0.5f;
    float smoothFlatness_ = 0.2f;
    float smoothChromaHue_ = 0.0f;
    int domPitch_ = 0;

    float shortEnergy_ = 0.15f;
    float longEnergy_ = 0.15f;
    float smoothHype_ = 0.35f;
    float shortPercE_ = 0.05f;
    float longPercE_ = 0.10f;
    float lowDensitySec_ = 0.0f;
    float curSectionDrop_ = 0.0f;
    float dropRefracSec_ = 0.0f;

    float smoothMelPitch_ = 0.5f;
    float prevMelPitchForVel_ = 0.5f;
    float smoothMelVel_ = 0.0f;
    float smoothMelStrength_ = 0.0f;
    float curMelOnset_ = 0.0f;
    float smoothMelPan_ = 0.0f;
    float prevMelBin_ = 24.0f;
    float avgHps_ = 0.5f;
    float peakHps_ = 2.0f;
    float prevRawMelStr_ = 0.0f;
    float lastLockedPitch_ = 0.5f;
    float melRefracSec_ = 0.0f;

    float smoothVocalLevel_ = 0.0f;
    float curVocalOnset_ = 0.0f;
    float prevRawVocal_ = 0.0f;
    float vocalRefracSec_ = 0.0f;
    float avgVocalScore_ = 12.0f;

    float holdPeakL_ = 0.0f;
    float holdPeakR_ = 0.0f;
    float avgKickFlux_ = 0.01f;
    float avgSnareFlux_ = 0.01f;
    float avgHihatFlux_ = 0.004f;
    float peakKickFlux_ = 0.08f;
    float peakSnareFlux_ = 0.05f;
    float prevKickFlux_ = 0.0f;
    float prev2KickFlux_ = 0.0f;
    float prevSnareFlux_ = 0.0f;
    float prev2SnareFlux_ = 0.0f;
    float kickRefracSec_ = 0.0f;
    float snareRefracSec_ = 0.0f;
    float curKick_ = 0.0f;
    float curSnare_ = 0.0f;
    float curHihat_ = 0.0f;
    float beat_ = 0.0f;

    float electronicScore_ = 0.5f;
    float midDensityEma_ = 0.3f;
};

} // namespace vinylviz
