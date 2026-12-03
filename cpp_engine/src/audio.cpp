// PCM synthesis and software mixing for audio.hpp. A single mixer
// thread renders ~46 ms chunks: the looping music bed (when active)
// with any pending effect voices summed over it, clamped to int16 and
// handed to the platform sink (SDL audio queue in platform_sdl.cpp).
// Without a registered sink the mixer idles and every play* call is a
// silent no-op, which is exactly what the headless simulation path wants.
#include "audio.hpp"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <functional>
#include <mutex>
#include <random>
#include <thread>
#include <utility>
#include <vector>

namespace engine {
namespace audio {

namespace {

constexpr int kSampleRate = 22050;
constexpr double kAudioPi = 3.14159265358979323846;
constexpr int kChunk = 1024;  // ~46 ms at 22050 Hz
constexpr size_t kMaxVoices = 16;

std::mutex gMutex;
std::condition_variable gCv;
bool gEnabled = true;
bool gMusicEnabled = true;
bool gMusicWanted = false;
bool gMixerStarted = false;
std::function<void(const std::vector<int16_t>&)> gSink;

struct Voice {
    std::vector<int16_t> samples;
    size_t pos = 0;
};
std::vector<Voice> gVoices;
long gMusicPhase = 0;  // next sample index within the music loop
std::atomic<long> gMusicEmitted{0};

bool musicActiveLocked() {
    return gEnabled && gMusicEnabled && gMusicWanted && static_cast<bool>(gSink);
}

// --- background music -------------------------------------------------------
// A 16-second loop of eight 2-second chords (triad + octave, Hz): a soft
// pad with a gentle half-second arpeggio over it. Each chord fades in and
// out, so chord changes and the loop wrap never click. The bed peaks far
// below the effect voices so moves and captures stay in front.

constexpr long kChordSamples = kSampleRate * 2;
constexpr long kLoopSamples = kChordSamples * 8;
constexpr double kChords[8][4] = {
    {130.81, 164.81, 196.00, 261.63},  // C
    {110.00, 130.81, 164.81, 220.00},  // Am
    {174.61, 220.00, 261.63, 349.23},  // F
    {196.00, 246.94, 293.66, 392.00},  // G
    {130.81, 164.81, 196.00, 261.63},  // C
    {164.81, 196.00, 246.94, 329.63},  // Em
    {174.61, 220.00, 261.63, 349.23},  // F
    {196.00, 246.94, 293.66, 392.00},  // G
};

double musicSample(long n) {
    long posInChord = n % kChordSamples;
    int chord = static_cast<int>((n / kChordSamples) % 8);
    double t = static_cast<double>(posInChord) / kSampleRate;
    double tAbs = static_cast<double>(n) / kSampleRate;
    double attack = std::min(1.0, t / 0.4);
    double release = 1.0;
    long releaseStart = kChordSamples - kSampleRate * 3 / 5;  // last 0.6 s
    if (posInChord > releaseStart)
        release = static_cast<double>(kChordSamples - posInChord) /
                  static_cast<double>(kChordSamples - releaseStart);
    double env = attack * release;
    const double* tones = kChords[chord];
    double pad = 0;
    for (int i = 0; i < 3; i++) pad += std::sin(2 * kAudioPi * tones[i] * tAbs);
    pad = pad / 3.0 * 0.35 * env;
    // One arpeggio note every half second, cycling the chord tones an
    // octave up with a fast decay.
    long halfSecond = kSampleRate / 2;
    int step = static_cast<int>(posInChord / halfSecond);
    double stepT = static_cast<double>(posInChord % halfSecond) / kSampleRate;
    double arpEnv = std::min(1.0, stepT / 0.01) * std::exp(-stepT * 6.0);
    double arp = std::sin(2 * kAudioPi * tones[step] * 2.0 * stepT) * 0.18 * arpEnv;
    return (pad + arp) * 0.30;
}

// --- mixer thread -------------------------------------------------------------

void mixerLoop() {
    std::vector<int16_t> chunk(static_cast<size_t>(kChunk));
    for (;;) {
        std::function<void(const std::vector<int16_t>&)> sink;
        bool music = false;
        {
            std::unique_lock<std::mutex> lock(gMutex);
            gCv.wait(lock, [] {
                return gSink && gEnabled && (musicActiveLocked() || !gVoices.empty());
            });
            music = musicActiveLocked();
            for (int i = 0; i < kChunk; i++) {
                double mix = 0;
                if (music) {
                    mix += musicSample(gMusicPhase) * 30000.0;
                    gMusicPhase++;
                    if (gMusicPhase >= kLoopSamples) gMusicPhase -= kLoopSamples;
                }
                for (auto& voice : gVoices)
                    if (voice.pos < voice.samples.size())
                        mix += voice.samples[voice.pos++];
                mix = std::max(-32767.0, std::min(32767.0, mix));
                chunk[static_cast<size_t>(i)] = static_cast<int16_t>(mix);
            }
            gVoices.erase(std::remove_if(gVoices.begin(), gVoices.end(),
                                         [](const Voice& v) {
                                             return v.pos >= v.samples.size();
                                         }),
                          gVoices.end());
            sink = gSink;
        }
        try {
            sink(chunk);
        } catch (...) {
            // Sound must never break the game.
        }
        if (music) gMusicEmitted.fetch_add(kChunk);
        // Pace production to real time; the SDL queue absorbs the jitter.
        std::this_thread::sleep_for(
            std::chrono::milliseconds(kChunk * 1000 / kSampleRate));
    }
}

// Call with gMutex held. The thread runs for the life of the process
// (detached, blocked on gCv when idle), matching the process-wide sink.
void ensureMixerLocked() {
    if (gMixerStarted) return;
    gMixerStarted = true;
    std::thread(mixerLoop).detach();
}

// --- effect synthesis ---------------------------------------------------------

std::vector<int16_t> makeTone(double freq, int ms, double volume) {
    int frames = static_cast<int>(kSampleRate * ms / 1000.0);
    std::vector<int16_t> data(static_cast<size_t>(frames));
    for (int i = 0; i < frames; i++) {
        double attack = std::min(1.0, i / (kSampleRate * 0.008));
        double env = attack * (1.0 - static_cast<double>(i) / frames);
        double v = std::sin(2 * kAudioPi * freq * i / kSampleRate) * env * volume;
        data[static_cast<size_t>(i)] = static_cast<int16_t>(v * 30000);
    }
    return data;
}

std::vector<int16_t> makeNoise(int ms, double volume) {
    int frames = static_cast<int>(kSampleRate * ms / 1000.0);
    std::vector<int16_t> data(static_cast<size_t>(frames));
    std::mt19937_64 rnd(42);
    std::normal_distribution<double> gauss(0.0, 1.0);
    for (int i = 0; i < frames; i++) {
        double env = 1.0 - static_cast<double>(i) / frames;
        data[static_cast<size_t>(i)] =
            static_cast<int16_t>(gauss(rnd) * 9000 * env * volume * 2);
    }
    return data;
}

void append(std::vector<int16_t>& dst, const std::vector<int16_t>& src) {
    dst.insert(dst.end(), src.begin(), src.end());
}

// Enqueues one effect voice for the mixer; never blocks the caller.
void enqueueVoice(std::vector<int16_t>&& samples) {
    if (samples.empty()) return;
    {
        std::lock_guard<std::mutex> lock(gMutex);
        if (!gEnabled || !gSink || gVoices.size() >= kMaxVoices) return;
        ensureMixerLocked();
        gVoices.push_back(Voice{std::move(samples), 0});
    }
    gCv.notify_one();
}

}  // namespace

void setEnabled(bool on) {
    {
        std::lock_guard<std::mutex> lock(gMutex);
        gEnabled = on;
        if (!on) gVoices.clear();
    }
    gCv.notify_one();
}

bool isEnabled() {
    std::lock_guard<std::mutex> lock(gMutex);
    return gEnabled;
}

void setSink(std::function<void(const std::vector<int16_t>&)> sink) {
    {
        std::lock_guard<std::mutex> lock(gMutex);
        gSink = std::move(sink);
        if (gSink) ensureMixerLocked();
    }
    gCv.notify_one();
}

void clearSink() {
    {
        std::lock_guard<std::mutex> lock(gMutex);
        gSink = nullptr;
        gVoices.clear();
    }
    gCv.notify_one();
}

bool backendReady() {
    std::lock_guard<std::mutex> lock(gMutex);
    return static_cast<bool>(gSink);
}

void initBackend() {}  // The SDL platform registers a sink; kept for API symmetry.

void shutdownBackend() {
    {
        std::lock_guard<std::mutex> lock(gMutex);
        gMusicWanted = false;
        gSink = nullptr;
        gVoices.clear();
    }
    gCv.notify_one();
}

void startMusic() {
    {
        std::lock_guard<std::mutex> lock(gMutex);
        gMusicWanted = true;
        ensureMixerLocked();
    }
    gCv.notify_one();
}

void stopMusic() {
    {
        std::lock_guard<std::mutex> lock(gMutex);
        gMusicWanted = false;
    }
    gCv.notify_one();
}

bool isMusicPlaying() {
    std::lock_guard<std::mutex> lock(gMutex);
    return musicActiveLocked();
}

void setMusicEnabled(bool on) {
    {
        std::lock_guard<std::mutex> lock(gMutex);
        gMusicEnabled = on;
    }
    gCv.notify_one();
}

bool isMusicEnabled() {
    std::lock_guard<std::mutex> lock(gMutex);
    return gMusicEnabled;
}

long musicSamplesEmitted() { return gMusicEmitted.load(); }

void playMove() { enqueueVoice(makeTone(660, 70, 0.35)); }
void playSelect() { enqueueVoice(makeTone(520, 45, 0.22)); }
void playCapture() {
    std::vector<int16_t> seq = makeNoise(120, 0.5);
    append(seq, makeTone(220, 110, 0.4));
    enqueueVoice(std::move(seq));
}
void playCheck() {
    std::vector<int16_t> seq = makeTone(880, 90, 0.35);
    append(seq, makeTone(1174, 130, 0.35));
    enqueueVoice(std::move(seq));
}
void playIllegal() { enqueueVoice(makeTone(140, 160, 0.4)); }
void playWin() {
    std::vector<int16_t> seq = makeTone(523, 130, 0.35);
    append(seq, makeTone(659, 130, 0.35));
    append(seq, makeTone(784, 130, 0.35));
    append(seq, makeTone(1046, 260, 0.4));
    enqueueVoice(std::move(seq));
}
void playDraw() {
    std::vector<int16_t> seq = makeTone(440, 200, 0.35);
    append(seq, makeTone(440, 200, 0.35));
    enqueueVoice(std::move(seq));
}

}  // namespace audio
}  // namespace engine
