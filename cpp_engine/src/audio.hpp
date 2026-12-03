// Synthesised audio: a continuous background-music loop plus sound
// effects, with no audio files. Tones, noise bursts and the music bed
// are generated as PCM samples and summed by a small software mixer
// (one looping music stream + concurrent effect voices) — the minimal
// equivalent of an SDL_mixer music channel plus effect channels, so no
// SDL_mixer dependency is needed.
//
// Backend: when the SDL2 platform is linked, mixed chunks are queued
// to the SDL audio device; otherwise every call is a silent no-op.
// Playback never blocks gameplay: play* calls only enqueue a voice,
// startMusic/stopMusic only flip mixer state, and failures (headless
// environment, no audio device) are swallowed silently.
#pragma once

#include <cstdint>
#include <functional>
#include <vector>

namespace engine {
namespace audio {

// Master switch: false silences both music and effects.
void setEnabled(bool on);
bool isEnabled();

// Must be called once by the GUI platform layer when audio output is
// available. The headless harness never calls it, so simulation runs
// silently and without touching any audio device.
void initBackend();
void shutdownBackend();
bool backendReady();

// Platform-layer hooks: the SDL backend registers a PCM sink that
// receives mixed 22050 Hz mono int16 samples. Declared here so the
// platform can link against the core without extra headers.
void setSink(std::function<void(const std::vector<std::int16_t>&)> sink);
void clearSink();

// Background music: a quiet synthesised chord loop that plays
// continuously while wanted. startMusic is called by the app on the
// game screen; stopMusic when leaving it. The user preference
// (setMusicEnabled, Settings toggle / M key) mutes the music bed
// without muting effects.
void startMusic();
void stopMusic();
bool isMusicPlaying();
void setMusicEnabled(bool on);
bool isMusicEnabled();
// Total music samples handed to the sink so far (test/diagnostic hook).
long musicSamplesEmitted();

void playMove();
void playSelect();
void playCapture();
void playCheck();
void playIllegal();
void playWin();
void playDraw();

}  // namespace audio
}  // namespace engine
