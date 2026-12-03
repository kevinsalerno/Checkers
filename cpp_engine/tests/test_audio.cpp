// Headless tests for the audio mixer: sound effects and the continuous
// background-music loop, verified through a capturing PCM sink (the same
// hook the SDL platform uses). No audio device or window is needed: the
// sink records the mixed 22050 Hz mono stream the device would receive.
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <thread>
#include <vector>

#include "test_framework.hpp"
#include "../src/audio.hpp"

namespace {

using testutil::check;

std::atomic<long long> gCaptured{0};    // samples received by the test sink
std::atomic<long long> gNonZero{0};     // samples with audible content
std::atomic<int> gPeak{0};              // max |sample| since the last reset

void captureSink(const std::vector<std::int16_t>& samples) {
    long long nz = 0;
    int peak = 0;
    for (std::int16_t s : samples) {
        if (s != 0) nz++;
        int a = s < 0 ? -static_cast<int>(s) : static_cast<int>(s);
        if (a > peak) peak = a;
    }
    gCaptured.fetch_add(static_cast<long long>(samples.size()));
    gNonZero.fetch_add(nz);
    int prev = gPeak.load();
    while (peak > prev && !gPeak.compare_exchange_weak(prev, peak)) {
    }
}

// Polls until `counter` exceeds `target` (or the timeout lapses).
bool waitBeyond(const std::atomic<long long>& counter, long long target, int timeoutMs) {
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (std::chrono::steady_clock::now() < deadline) {
        if (counter.load() > target) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return counter.load() > target;
}

bool waitMusicBeyond(long target, int timeoutMs) {
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeoutMs);
    while (std::chrono::steady_clock::now() < deadline) {
        if (engine::audio::musicSamplesEmitted() > target) return true;
        std::this_thread::sleep_for(std::chrono::milliseconds(10));
    }
    return engine::audio::musicSamplesEmitted() > target;
}

void silentWithoutBackend() {
    engine::audio::shutdownBackend();
    engine::audio::setEnabled(true);
    engine::audio::setMusicEnabled(true);
    // No sink registered: every call must be a safe no-op (headless mode).
    engine::audio::playMove();
    engine::audio::playCapture();
    engine::audio::playWin();
    engine::audio::startMusic();
    check(!engine::audio::backendReady(), "audio: no backend without a sink");
    check(!engine::audio::isMusicPlaying(), "audio: music cannot play without a sink");
    engine::audio::stopMusic();
}

void effectsThroughMixer() {
    gCaptured = 0;
    gNonZero = 0;
    gPeak = 0;
    engine::audio::setSink(captureSink);
    check(engine::audio::backendReady(), "audio: backend ready once a sink is set");
    engine::audio::playMove();
    check(waitBeyond(gCaptured, 0, 2000), "audio: move effect reaches the sink");
    check(gNonZero.load() > 0, "audio: move effect is audible (non-silent)");
    check(gPeak.load() > 1000, "audio: move effect has real amplitude");
}

void musicLoopIsContinuous() {
    long musicBefore = engine::audio::musicSamplesEmitted();
    long long capturedBefore = gCaptured.load();
    long long nonZeroBefore = gNonZero.load();
    gPeak = 0;
    engine::audio::startMusic();
    check(engine::audio::isMusicPlaying(), "audio: music reports playing after start");
    check(waitMusicBeyond(musicBefore, 2000), "audio: music samples flow after start");
    // Let it run: a looping bed keeps producing, it does not one-shot.
    long musicMid = engine::audio::musicSamplesEmitted();
    std::this_thread::sleep_for(std::chrono::milliseconds(400));
    check(engine::audio::musicSamplesEmitted() > musicMid,
          "audio: music keeps flowing (continuous loop)");
    check(gCaptured.load() > capturedBefore, "audio: sink receives the music bed");
    check(gNonZero.load() > nonZeroBefore, "audio: music bed is audible (non-silent)");
    int musicPeak = gPeak.load();
    check(musicPeak > 200, "audio: music bed has audible amplitude");
    check(musicPeak < 16000, "audio: music bed stays quiet under the effects");

    // An effect mixes over the music instead of stalling or replacing it.
    long musicAtCapture = engine::audio::musicSamplesEmitted();
    engine::audio::playCapture();
    std::this_thread::sleep_for(std::chrono::milliseconds(350));
    check(engine::audio::musicSamplesEmitted() > musicAtCapture,
          "audio: music continues under a capture effect");
    check(engine::audio::isMusicPlaying(), "audio: still playing after an effect");

    engine::audio::stopMusic();
    check(!engine::audio::isMusicPlaying(), "audio: music reports stopped after stop");
    // Allow one in-flight chunk to land, then the counter must freeze.
    std::this_thread::sleep_for(std::chrono::milliseconds(200));
    long frozen = engine::audio::musicSamplesEmitted();
    std::this_thread::sleep_for(std::chrono::milliseconds(300));
    check(engine::audio::musicSamplesEmitted() == frozen,
          "audio: no music samples after stop");
}

void musicPreferenceMutesOnlyMusic() {
    engine::audio::setMusicEnabled(false);
    engine::audio::startMusic();
    check(!engine::audio::isMusicPlaying(),
          "audio: disabled music preference mutes the bed");
    long frozen = engine::audio::musicSamplesEmitted();
    long long capturedBefore = gCaptured.load();
    engine::audio::playSelect();
    check(waitBeyond(gCaptured, capturedBefore, 2000),
          "audio: effects still play while music is muted");
    check(engine::audio::musicSamplesEmitted() == frozen,
          "audio: effect chunks are not counted as music");
    engine::audio::setMusicEnabled(true);
    check(engine::audio::isMusicPlaying(),
          "audio: re-enabling music resumes the wanted bed");
    engine::audio::stopMusic();
    engine::audio::shutdownBackend();
    check(!engine::audio::backendReady(), "audio: shutdown releases the backend");
    // Restore defaults for any later suite.
    engine::audio::setEnabled(true);
    engine::audio::setMusicEnabled(true);
}

}  // namespace

int runAudioTests() {
    testutil::reset();
    silentWithoutBackend();
    effectsThroughMixer();
    musicLoopIsContinuous();
    musicPreferenceMutesOnlyMusic();
    return testutil::report("AudioTests");
}
