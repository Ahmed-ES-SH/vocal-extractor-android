"""Independent numpy re-implementation of audio-separator's MDX demix (overlap 0.25), used only
to cross-check the Kotlin separator against UVR's algorithm.

Usage: python3 tools/ref_demix.py MODEL.onnx song_44k_stereo.wav KOTLIN_VOCALS.f32 [n_fft dim_f]
  Kim Vocal 2:   models/Kim_Vocal_2.onnx ... core/build/real-model/vocals_standard.f32        (n_fft 7680, dim_f 3072, default)
  quick model:   models/UVR_MDXNET_3_9662.onnx ... core/build/real-model/vocals_quick_standard.f32 6144 2048
(the .f32 files are written by RealModelTest). Needs: pip install numpy onnxruntime soundfile"""
import sys, numpy as np, onnxruntime as ort, soundfile as sf

model, wav, kout = sys.argv[1:4]
n_fft, dim_f = (int(sys.argv[4]), int(sys.argv[5])) if len(sys.argv) > 5 else (7680, 3072)
hop, dim_t = 1024, 256
trim = n_fft // 2
chunk = hop * (dim_t - 1)
win = 0.5 - 0.5 * np.cos(2 * np.pi * np.arange(n_fft) / n_fft)  # torch periodic hann

def stft(x):  # x: (2, chunk) -> (4, dim_f, dim_t)
    out = np.zeros((4, dim_f, dim_t), np.float32)
    for c in range(2):
        p = np.pad(x[c].astype(np.float64), (n_fft // 2, n_fft // 2), mode="reflect")
        frames = np.stack([p[t * hop:t * hop + n_fft] * win for t in range(dim_t)], 1)
        S = np.fft.rfft(frames, axis=0)[:dim_f]
        out[2 * c], out[2 * c + 1] = S.real, S.imag
    return out

def istft(s):
    y = np.zeros((2, chunk))
    total = n_fft + hop * (dim_t - 1)
    env = np.zeros(total)
    for t in range(dim_t):
        env[t * hop:t * hop + n_fft] += win ** 2
    for c in range(2):
        S = np.zeros((n_fft // 2 + 1, dim_t), complex)
        S[:dim_f] = s[2 * c] + 1j * s[2 * c + 1]
        fr = np.fft.irfft(S, n=n_fft, axis=0) * win[:, None]
        acc = np.zeros(total)
        for t in range(dim_t):
            acc[t * hop:t * hop + n_fft] += fr[:, t]
        acc = acc / np.where(env > 1e-11, env, 1)
        y[c] = acc[n_fft // 2:n_fft // 2 + chunk]
    return y

mix, sr = sf.read(wav, dtype="float32")
mix = mix.T.copy()
peak = np.abs(mix).max()
if peak > 0.9:
    mix *= 0.9 / peak
sess = ort.InferenceSession(model, providers=["CPUExecutionProvider"])
gen = chunk - 2 * trim
pad = gen + trim - mix.shape[-1] % gen
mixture = np.concatenate([np.zeros((2, trim), np.float32), mix, np.zeros((2, pad), np.float32)], 1)
step = int(0.75 * chunk)
result = np.zeros((2, mixture.shape[-1]))
divider = np.zeros((2, mixture.shape[-1]))
for i in range(0, mixture.shape[-1], step):
    end = min(i + chunk, mixture.shape[-1])
    w = np.hanning(end - i)
    part = mixture[:, i:end]
    if end - i < chunk:
        part = np.concatenate([part, np.zeros((2, chunk - (end - i)), np.float32)], 1)
    spec = stft(part)
    spec[:, :3, :] = 0
    pred = sess.run(None, {"input": spec[None]})[0][0]
    y = istft(pred)
    result[:, i:end] += y[:, :end - i] * w
    divider[:, i:end] += w
ref = (result / divider)[:, trim:-trim][:, :mix.shape[-1]]
if peak > 0.9:
    ref *= peak / 0.9  # same restore as the app

k = np.fromfile(kout, "<f4").reshape(-1, 2).T
print("frames ref", ref.shape[1], "kotlin", k.shape[1])
n = min(ref.shape[1], k.shape[1])
r, kk = ref[:, :n], k[:, :n]
err = r - kk
snr = 10 * np.log10((r ** 2).sum() / (err ** 2).sum())
inner = slice(44100, n - 4 * 44100)  # leave out the tail where the reference's last window differs
snr_in = 10 * np.log10((r[:, inner] ** 2).sum() / ((err[:, inner]) ** 2).sum())
print(f"vocals rms {np.sqrt((r**2).mean()):.4f}, mix peak {peak:.3f}")
print(f"agreement Kotlin vs numpy reference: whole {snr:.1f} dB, inner {snr_in:.1f} dB")
mixr = mixture[:, trim:trim + n] * (peak / 0.9 if peak > 0.9 else 1)
print(f"vocals/mix energy ratio {(r**2).sum() / (mixr**2).sum():.3f}")
