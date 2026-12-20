# Vocal Extractor (Android / Kotlin)

A personal Android app with one job: give it a YouTube link to a song (5 minutes at most), and it removes the music **on the phone** and saves only the singer's voice as an **MP3** in `Music/VocalExtractor`.

> For personal use only: downloading audio from YouTube is against YouTube's terms of service.

---

## Key points

| Topic | Decision |
|---|---|
| Where separation runs | On the phone; no server, no internet after the audio is downloaded |
| Model | **Kim Vocal 2** (MDX-Net from the UVR model repository), 67 MB ONNX file |
| Inference | ONNX Runtime; engine picked per phone by a one-time speed test (CPU, XNNPACK or NNAPI/NPU) |
| YouTube | NewPipeExtractor (no API key, no account) |
| Length limit | Checked from the video metadata **before** downloading (over 300 s is refused with a clear message), and again after decoding |
| Output | Stereo MP3, 192 kbps, 44.1 kHz, in `Music/VocalExtractor` |
| Background work | WorkManager job in a foreground service with a progress notification and a Stop button |
| Interruptions | Checkpoint after every chunk: if Android stops or kills the job, it resumes from the last finished chunk |
| Memory | The song is processed in 5.9-second chunks, so memory use is constant whatever the song length |
| Install | Plain APK (not Google Play), signed with the debug key |

---

## How it works

```
YouTube link
  → read video details (title, length, audio streams)          NewPipeExtractor
  → refuse if longer than 5 min, live, or of unknown length
  → download the audio track only (M4A preferred, then Opus)   OkHttp, range requests
  → decode to 44.1 kHz stereo floats on disk                   MediaCodec + resampler
  → for each chunk (261,120 samples): STFT → model → iSTFT     Kotlin FFT + ONNX Runtime
      the model runs on the main worker thread while a helper thread
      prepares the next chunk and finishes the previous one
  → overlap-add with a Hann window, exactly like UVR
  → checkpoint (accumulators + vocals written so far)
  → encode the MP3                                              jump3r (pure-Java LAME)
  → save to Music/VocalExtractor                                MediaStore (no storage permission)
```

Every step leaves a marker in the job folder (`cache/jobs/<video id>`), so a restarted job skips what is already done.

---

## Build and install

### Requirements
- A recent Android Studio (Ladybug or newer), or JDK 17 + Android SDK 35.
- Internet on the first build to fetch libraries (Google Maven, Maven Central, JitPack).

### Build the APK
In Android Studio: open the folder, wait for Gradle sync, then `Build > Generate App Bundles or APKs > Build APK(s)` with the **release** variant.

From a terminal:

```bash
./gradlew :app:assembleRelease
# output:
# app/build/outputs/apk/release/app-release.apk
```

**Use the release build on the phone.** The Run button in Android Studio installs the *debug* build, where the Kotlin audio code and the MP3 encoder run several times slower. The release build here is signed with the debug key, so it installs without setting up a keystore.

### Install on the phone
```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```
Or copy the APK to the phone, open it and allow installs from unknown sources. Minimum Android 10 (API 29); built for `arm64-v8a` only.

### First run
1. **Model file**: tap *Download model* (from the UVR repository on GitHub) or *Import from file*. The app checks the SHA-256 `ce74ef3b6a6024ce44211a07be9cf8bc6d87728cc852a68ab34eb8e58cde9c8b` and refuses any other file.
2. **Speed test**: tap *Run speed test* once (1 to 3 minutes, keep the app open). It runs one real chunk on each engine, checks each result against the plain CPU result, and keeps the fastest correct one.
3. **Background**: tap *Allow* on the battery card so Android does not pause long jobs, and so a paused job can restart on its own.

### Use
- Paste a link, or use **Share** in the YouTube app and pick Vocal Extractor.
- *Fast mode* is optional (see below).
- Keeping the app on screen is fastest; the screen stays on while a job runs. You can also leave the app: the notification shows progress and has a Stop button.

---

## Speed

The model needs about **760 billion floating-point operations per chunk**. A 5-minute song is 68 chunks in standard mode and 53 in fast mode.

| Where | Time per chunk | 5-minute song (standard) |
|---|---|---|
| Test machine (4 Xeon cores, CPU) | 2.1 s | about 2.5 min |
| Phone (Dimensity 7400), CPU, estimate | 8 to 15 s | about 9 to 17 min |
| Phone with a working NPU (NNAPI), estimate | unknown until the speed test runs | could be several times faster |

The speed card in the app shows the real figure for your phone after the speed test. Things that make it slower:
- **Debug build**: use the release APK.
- **App in the background**: Android gives background apps fewer and slower cores, and some phone makers pause them. Keep the app on screen, and allow it to ignore battery optimisation.
- **Heat**: long full-load runs make the phone lower its clock speed. The diagnostics log records the phone's heat state.

### Engines
- **CPU** (ONNX Runtime's own kernels): always works; the speed test also tries "all cores" against "big cores only".
- **XNNPACK**: another set of CPU kernels, sometimes faster on ARM.
- **NNAPI (half precision)**: hands the parts of the model the phone supports to its NPU/GPU (MediaTek APU). Driver quality varies by phone, so the speed test checks the output against the CPU result and only uses NNAPI if it matches. If the NNAPI driver crashes the app during the test, the app remembers this and never tries NNAPI again.

### Modes
- **Standard**: 25% overlap between chunks blended with a Hann window (UVR/audio-separator default). Smoothest joins.
- **Fast**: UVR's classic step (chunk minus 7,680 samples) with no extra overlap. About 22% fewer model runs; very small differences can appear where chunks meet.

---

## Diagnostics

*Share diagnostics* sends the log of the last job as text: device, engine, speed-test results, time of every chunk (model and side work), the phone's heat state and whether the app was on screen (every 10 chunks), and the reason if Android stopped the job. Send it along when something is slow or stops.

---

## Project layout

```
core/   Pure Kotlin/JVM (no Android), tested on the desktop
  audio/       mixed-radix FFT (size 7680), STFT/iSTFT, resampler, MP3 encoder, float staging files
  separation/  model spec, chunk plan, pipelined separator, checkpoints, ONNX model runner, speed test
  pipeline/    5-minute policy, resumable pipeline, cancellation, job log interface
  youtube/     link parsing, audio stream choice, download via NewPipeExtractor
app/    Android app (Jetpack Compose; English and Arabic UI)
  ui/          main screen, view model
  work/        ExtractionWorker (foreground service), notifications, errors, diagnostics log
  audio/       MediaCodecDecoder (M4A/Opus)
  model/       ModelManager (download/import with SHA-256 check)
  settings/    engine choice from the speed test
  storage/     Mp3Saver (MediaStore → Music/VocalExtractor)
tools/  fetch_model.sh (model for desktop tests), ref_demix.py (numpy reference of UVR's algorithm)
```

---

## Tests

### Run on the desktop
`./gradlew :core:test` — 36 tests, all passing:
- **FFT** matches the DFT definition for all sizes; round trip error below 1e-11.
- **STFT/iSTFT** reconstruct above 65 dB; channel layout matches the model; lowest 3 bins zeroed like UVR.
- **Chunking and overlap**: an identity model returns the song unchanged for many lengths in both modes, with exactly the right length and number of model runs (68 / 53 for 5 minutes).
- **Resume**: resuming from *every* checkpoint gives output identical to an uninterrupted run; a job stopped mid-separation and run again skips decoding, re-runs only the interrupted chunk and produces a byte-identical MP3; a job stopped during MP3 encoding does no model runs when resumed; damaged or mismatched checkpoints are ignored.
- **Cancel** stops a running model within a fraction of a second.
- **Normalisation**, **resampler** (48 → 44.1 kHz), **MP3** (valid 192 kbps frames; decoded with ffmpeg ≈ 30 dB, normal for MP3), **5-minute policy**, **pipeline** progress order, **YouTube links** (14 valid shapes, 10 invalid), **audio stream choice**.

### Real model on a real song
```bash
tools/fetch_model.sh models
./gradlew :core:test --tests '*RealModelTest*' \
  -PmodelPath=$PWD/models/Kim_Vocal_2.onnx -PtestAudio=/path/song_44k_stereo.wav
python3 tools/ref_demix.py models/Kim_Vocal_2.onnx /path/song_44k_stereo.wav core/build/real-model/vocals_standard.f32
```
On 30 seconds of "Let's Go Fishin'" (Karissa Hobbs, CC BY 3.0) the Kotlin output **matches** an independent numpy implementation of UVR/audio-separator's algorithm to 135 dB (float rounding only). The test also runs the speed test (on the desktop, XNNPACK and NNAPI are correctly reported as unavailable) and writes `core/build/real-model/job/vocals.mp3`.

### Not tested here (needs the phone or Android Studio)
The development environment cannot reach Google Maven or YouTube, so:
- The **APK build** itself was not run. The app code was compiled against Android 15 framework classes and Compose (with stand-ins for the AndroidX libraries).
- **Live YouTube** fetching and downloading, **MediaCodec** decoding, **MediaStore** saving, notifications, **NNAPI/XNNPACK** on the phone, and real phone speed.

---

## Notes

- **YouTube changes often.** If fetching videos suddenly stops working, update NewPipeExtractor (`newpipeExtractor` in `gradle/libs.versions.toml`).
- **Licences**: NewPipeExtractor is GPL-3.0, so if you distribute the app it must be open source under the same licence. jump3r is LGPL, ONNX Runtime is MIT. Kim Vocal 2 comes from the public UVR model repository (KimberleyJensen).
- **Privacy**: no audio leaves the phone. The only connections are YouTube, and GitHub for the first model download.
- **Temporary files** (`cache/jobs/<video id>`) are deleted after a job finishes, fails or is stopped by you. They are kept only when Android stops the job, so it can resume.
- **Foreground service type**: "special use" on Android 14+ (no daily time limit). Google Play would require a justification for it; this app is not on Google Play.
- **Minify** is off. If you turn it on, the needed ProGuard rules (Rhino, NewPipe, ONNX Runtime) are in `app/proguard-rules.pro`.
