import subprocess
import numpy as np

W, H = 480, 270
FSIZE = W * H

def load_frames(path, max_frames=900):
    cmd = ["ffmpeg", "-v", "error", "-i", path, "-vf", f"scale={W}:{H},format=gray,fps=30",
           "-f", "rawvideo", "-"]
    p = subprocess.Popen(cmd, stdout=subprocess.PIPE)
    frames = []
    while True:
        buf = p.stdout.read(FSIZE)
        if len(buf) < FSIZE:
            break
        frames.append(np.frombuffer(buf, dtype=np.uint8).reshape(H, W).astype(np.float32))
        if len(frames) >= max_frames:
            break
    p.terminate()
    return frames

def phase_shift(a, b):
    # shift of b relative to a (content movement), subpixel via centroid around peak
    fa = np.fft.fft2(a - a.mean())
    fb = np.fft.fft2(b - b.mean())
    cross = fa * np.conj(fb)
    cross /= (np.abs(cross) + 1e-8)
    corr = np.abs(np.fft.ifft2(cross))
    y, x = np.unravel_index(np.argmax(corr), corr.shape)
    # centroid refinement (3x3)
    dx = dy = 0.0
    total = 0.0
    for oy in (-1, 0, 1):
        for ox in (-1, 0, 1):
            w = corr[(y + oy) % H, (x + ox) % W]
            dx += ox * w
            dy += oy * w
            total += w
    if total > 0:
        dx /= total
        dy /= total
    sx = x + dx
    sy = y + dy
    if sx > W // 2:
        sx -= W
    if sy > H // 2:
        sy -= H
    # cross = A * conj(B): peak at shift of A w.r.t. B; content of b moved by (-sx,-sy) vs a
    return -sx, -sy

def moving_avg(v, win):
    if len(v) == 0:
        return v
    out = np.empty_like(v)
    half = win // 2
    cs = np.concatenate([[0.0], np.cumsum(v)])
    for i in range(len(v)):
        lo = max(0, i - half)
        hi = min(len(v), i + half + 1)
        out[i] = (cs[hi] - cs[lo]) / (hi - lo)
    return out

def analyze(path, label):
    frames = load_frames(path)
    print(f"{label}: {len(frames)} frames @ {W}x{H}")
    shifts = np.array([phase_shift(frames[i], frames[i + 1]) for i in range(len(frames) - 1)])
    # reject phase-correlation outliers (|shift| > 40px at 480w in one 1/30s frame is implausible)
    ok = (np.abs(shifts[:, 0]) <= 40) & (np.abs(shifts[:, 1]) <= 40)
    print(f"  rejected outliers: {int((~ok).sum())}/{len(shifts)}")
    shifts = shifts[ok]
    dx, dy = shifts[:, 0], shifts[:, 1]
    speed = np.hypot(dx, dy)
    print(f"  per-frame shift px: median={np.median(speed):.2f} p90={np.percentile(speed, 90):.2f} max={speed.max():.2f}")
    print(f"  range dx [{dx.min():.1f},{dx.max():.1f}] dy [{dy.min():.1f},{dy.max():.1f}] (480px-wide scale)")
    print(f"  RMS dx={np.sqrt(np.mean(dx**2)):.2f} dy={np.sqrt(np.mean(dy**2)):.2f} px/frame; mean|dx|={np.mean(np.abs(dx)):.2f} mean|dy|={np.mean(np.abs(dy)):.2f}")
    for win in (11, 21):
        sdx, sdy = moving_avg(dx, win), moving_avg(dy, win)
        rx, ry = dx - sdx, dy - sdy
        rms = float(np.sqrt(np.mean(rx ** 2 + ry ** 2)))
        # only during definite motion (smoothed speed > 0.8 px/frame)
        motion = np.hypot(sdx, sdy) > 0.8
        rms_motion = float(np.sqrt(np.mean(rx[motion] ** 2 + ry[motion] ** 2))) if motion.sum() > 10 else float("nan")
        print(f"  win={win}: jitter RMS residual = {rms:.3f} px/frame (motion-only: {rms_motion:.3f}, motion frames={int(motion.sum())})")
    return shifts

import sys
if len(sys.argv) > 2:
    print(f"=== {sys.argv[2]} (control) ===")
    analyze(sys.argv[1], sys.argv[2])
    print(f"\n=== {sys.argv[4]} ===")
    analyze(sys.argv[3], sys.argv[4])
else:
    print("=== OFF (control) ===")
    analyze("investigation/motion_OFF_52_1080.mp4", "OFF")
    print("\n=== SUPER session (BOTH) ===")
    analyze("investigation/motion_SUPER_52_1080.mp4", "SUPER")
