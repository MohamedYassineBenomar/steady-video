#!/usr/bin/env python3
"""Tests the core on a computer: films with a known camera path, and real shaky films. bench.py out-folder [films...] [--real-only]"""
import json, subprocess, sys, time
from pathlib import Path
import cv2, numpy as np
sys.path.insert(0, str(Path(__file__).parent))
from measure import frames, motion, shake

HERE = Path(__file__).parent; OUT = Path(sys.argv[1]); OUT.mkdir(parents=True, exist_ok=True)
FPS = 30; rng = np.random.default_rng(7); failed = []

def check(name, ok, text):
    print(("ok    " if ok else "FAIL  ") + name + ": " + text, flush=True)
    if not ok: failed.append(name)

def build():
    subprocess.run(["g++", "-std=c++17", "-O3", "-ffast-math", "-Wall", "-Wextra", "-o", OUT / "bench", HERE / "bench.cpp", HERE / "../app/src/main/cpp/steady.cpp"], check=True)

def steady(film, crop, *wishes, fps=FPS):
    """Runs the core and gives back what it printed and the map of every picture."""
    raw = OUT / "film.grey"; n = 0
    with open(raw, "wb") as f:
        for p in frames(film):
            H, W = p.shape[:2]; k = 640 / max(W, H); w, h = (int(W * k) // 4 * 4, int(round(H * k / 2)) * 2)
            f.write(cv2.resize(cv2.cvtColor(p, cv2.COLOR_BGR2GRAY), (w, h), interpolation=cv2.INTER_AREA).tobytes()); n += 1
    (OUT / "times.txt").write_text("\n".join(str(i / fps) for i in range(n)))
    said = subprocess.run([OUT / "bench", raw, str(w), str(h), str(W), str(H), str(crop), OUT / "times.txt", OUT / "out.mesh", OUT / f"{Path(film).stem}-{int(crop * 100):02d}{'-'.join(('', *wishes))}.csv", *wishes], check=True, capture_output=True, text=True).stdout
    raw.unlink()
    return json.loads(said), np.fromfile(OUT / "out.mesh", np.float32).reshape(n, 33, 33, 2)

def write(path, pictures, fps=FPS):
    first = next(pictures); h, w = first.shape[:2]
    p = subprocess.Popen(["ffmpeg", "-v", "error", "-y", "-f", "rawvideo", "-pix_fmt", "bgr24", "-s", f"{w}x{h}", "-r", str(fps), "-i", "-", "-vf", "scale=out_color_matrix=bt709:out_range=tv", "-colorspace", "bt709", "-color_primaries", "bt709", "-color_trc", "bt709", "-color_range", "tv", "-c:v", "libx264", "-preset", "veryfast", "-crf", "18", "-pix_fmt", "yuv420p", str(path)], stdin=subprocess.PIPE)
    p.stdin.write(first.tobytes())
    for f in pictures: p.stdin.write(f.tobytes())
    p.stdin.close(); assert p.wait() == 0

def render(film, mesh, out, fps=FPS):
    outside = []
    def pictures():
        for i, f in enumerate(frames(film)):
            H, W = f.shape[:2]; m = mesh[i]
            outside.append(max(0, -m.min() * W, (m.max() - 1) * W))
            # the same straight lines between the corners of the mesh as on the phone
            ys, xs = np.mgrid[0:H, 0:W].astype(np.float32); big = cv2.remap(m, (xs + .5) * 32 / W, (ys + .5) * 32 / H, cv2.INTER_LINEAR)
            yield cv2.remap(f, big[..., 0] * W - .5, big[..., 1] * H - .5, cv2.INTER_CUBIC, borderMode=cv2.BORDER_REPLICATE)
    write(out, pictures(), fps); return max(outside)

def slices(name, *films):
    """One column of the picture through time, one strip per film: a calm film gives smooth lines."""
    strips = []
    for film in films:
        cols, rows = [], []
        for f in frames(film, 500):
            f = cv2.resize(f, (640, 640 * f.shape[0] // f.shape[1])); cols.append(f[:, 320]); rows.append(f[f.shape[0] // 2])
        strips += [cv2.resize(np.stack(cols, 1), (1000, 300)), cv2.resize(np.stack(rows, 1), (1000, 300)), np.full((8, 1000, 3), 255, np.uint8)]
    cv2.imwrite(str(OUT / f"{name}-slices.jpg"), np.concatenate(strips), [1, 88])

def sheet(name, before, after):
    a, b = list(frames(before, 400)), list(frames(after, 400)); pick = np.linspace(5, len(a) - 6, 5).astype(int)
    size = (480, 480 * a[0].shape[0] // a[0].shape[1])
    cv2.imwrite(str(OUT / f"{name}-sheet.jpg"), np.concatenate([np.concatenate([cv2.resize(x[i], size) for x in (a, b)], 1) for i in pick]), [1, 88])

# ---------------------------------------------------------------- made-up films with a known camera

def scene(size=4096):
    img = np.full((size, size, 3), 128, np.float32)
    for o in range(3, 11):
        img += cv2.resize(rng.normal(0, 1, (2 ** o, 2 ** o, 3)).astype(np.float32), (size, size), interpolation=cv2.INTER_CUBIC) * 60 / (o - 1)
    img = np.clip(img, 0, 255).astype(np.uint8)
    for _ in range(900):
        x, y = rng.integers(0, size, 2); w, h = rng.integers(15, 260, 2); c = rng.integers(0, 255, 3).tolist()
        if rng.random() < .6: cv2.rectangle(img, (int(x), int(y)), (int(x + w), int(y + h)), c, -1)
        else: cv2.putText(img, "STEADY"[:rng.integers(1, 7)], (int(x), int(y)), cv2.FONT_HERSHEY_SIMPLEX, float(rng.uniform(.8, 4)), c, int(rng.integers(2, 9)))
    return cv2.GaussianBlur(img, (0, 0), 1)

def noise(n, low, high, rate):
    """Random movement between two frequencies, size 1."""
    f = np.fft.rfftfreq(n, 1 / rate); s = np.fft.rfft(rng.normal(size=n)); s[(f < low) | (f > high)] = 0; s /= np.maximum(f, .3); x = np.fft.irfft(s, n); return x / x.std()

def rodrigues(v): return cv2.Rodrigues(np.asarray(v, float))[0]

def film(name, world, seconds=8, seed=None, W=1280, H=720, lens=.8, readout=.02, tremor=.006, walk=.012, roll=.008, pan=.0, mover=False, grain=3):
    global rng
    if seed is not None: rng = np.random.default_rng(seed)
    fine = 1000; n = int(seconds * FPS); m = int((seconds + 2) * fine); t = np.arange(m) / fine - 1
    rx = noise(m, 4, 11, fine) * tremor + noise(m, .5, 3, fine) * walk; ry = noise(m, 4, 11, fine) * tremor + noise(m, .5, 3, fine) * walk + pan * np.sin(t * .8); rz = noise(m, .5, 7, fine) * roll
    at = lambda s: rodrigues([0, np.interp(s, t, ry), 0]) @ rodrigues([np.interp(s, t, rx), 0, 0]) @ rodrigues([0, 0, np.interp(s, t, rz)])
    F = W * lens; S = world.shape[0]; truth = []
    def pictures():
        xs = (np.arange(W) - W / 2 + .5) / F
        for i in range(n):
            mx = np.empty((H, W), np.float32); my = np.empty((H, W), np.float32); rows = np.arange(0, H + 8, 8); R = np.stack([at(i / FPS + readout * (r / H - .5)) for r in rows])
            for y in range(H):
                k = y // 8; a = (y % 8) / 8; M = R[k] * (1 - a) + R[min(k + 1, len(R) - 1)] * a; v = M @ np.stack([xs, np.full(W, (y - H / 2 + .5) / F), np.ones(W)])
                mx[y] = v[0] / v[2] * F + S / 2; my[y] = v[1] / v[2] * F + S / 2
            f = cv2.remap(world, mx, my, cv2.INTER_LINEAR, borderMode=cv2.BORDER_REFLECT).astype(np.float32)
            if mover: x = int(W * (.1 + .6 * i / n)); f[H // 3:, x:x + W // 5] = f[H // 3:, x:x + W // 5][:, ::-1] * .3 + world[200:200 + H - H // 3, 200:200 + W // 5] * .7
            f = f * (1 + .1 * np.sin(i / 20)) + rng.normal(0, grain, f.shape); yield np.clip(f, 0, 255).astype(np.uint8)
    write(OUT / f"{name}.mp4", pictures())
    for i in range(n - 1): truth.append(cv2.Rodrigues(at(i / FPS).T @ at((i + 1) / FPS))[0][:, 0])
    return np.array(truth), F

def made_up():
    world = scene()
    kinds = {"walk": {}, "violent": dict(tremor=.012, walk=.03, roll=.02, readout=.028), "pan": dict(pan=.3, lens=.7), "global-shutter": dict(readout=0), "mover": dict(mover=True, pan=.1),
             "upside-down": dict(readout=-.015), "tele": dict(lens=1.5, tremor=.004, walk=.008), "tall": dict(W=720, H=1280, lens=1.42), "tripod": dict(tremor=1e-5, walk=1e-5, roll=1e-5)}
    for name, k in kinds.items():
        truth, F = film(name, world, **k); said, mesh = steady(OUT / f"{name}.mp4", .14); turns = np.array(said["turns"]); lens = said["lens"] * max(k.get("W", 1280), k.get("H", 720))
        px = lambda d, f: float(np.sqrt((d[:, 0] ** 2 + d[:, 1] ** 2).mean()) * f)
        size = px(truth, F); wrong = float(np.sqrt(((turns[:, :2] * lens - truth[:, :2] * F) ** 2).sum(1).mean())); rollWrong = float(np.sqrt(((turns[:, 2] - truth[:, 2]) ** 2).mean()) * 640)
        over = render(OUT / f"{name}.mp4", mesh, OUT / f"{name}-steady.mp4"); a, b = shake(motion(OUT / f"{name}.mp4")), shake(motion(OUT / f"{name}-steady.mp4"))
        if name in ("walk", "violent", "pan"): slices(name, OUT / f"{name}.mp4", OUT / f"{name}-steady.mp4")
        text = f"movement {size:.1f} px, error {wrong:.2f} px, roll error {rollWrong:.2f} px, readout {said['readout']*1000:.1f} ms (true {k.get('readout', .02)*1000:.0f}), lens {said['lens']:.2f}, crop {said['crop']:.3f}, outside {over:.2f} px, shake {a:.2f} -> {b:.2f}, {said['msTrack']:.1f} ms/picture, finish {said['sFinish']:.1f} s, plan {said['sPlan']:.1f} s"
        each = np.sqrt(((turns[:, :2] * lens - truth[:, :2] * F) ** 2).sum(1)); worst = np.argsort(-each)[:5]
        if each.max() > 1.5: text += " | worst " + ", ".join(f"{i}: {each[i]:.1f} of {np.hypot(*truth[i, :2]) * F:.0f} px" for i in worst)
        limit = {"violent": .22, "tripod": 9}.get(name, .12)
        check(name, wrong < max(.25, .03 * size) and over < .5 and b < max(.25, limit * a) and (name == "tripod" or abs(said["readout"] - k.get("readout", .02)) < .005), text)
        if name == "tripod": check("tripod stays as it is", said["crop"] < .02, f"crop {said['crop']:.3f}")

def advanced():
    """The advanced options, each against what it promises."""
    world = scene(); k = dict(seconds=5, grain=1, seed=3, tremor=.009, walk=.02, readout=.025); bent = OUT / "bent.mp4"; film("bent", world, **k); film("straight", world, **{**k, "readout": 0}); a = shake(motion(bent))
    def apart(one, two):
        """How far the same points lie apart in two films, picture by picture: the usual distance and the worst twentieth."""
        far = []
        for f, g in list(zip(frames(one), frames(two)))[3:-3:3]:
            f, g = (cv2.cvtColor(x, cv2.COLOR_BGR2GRAY)[90:-90, 160:-160] for x in (f, g)); p = cv2.goodFeaturesToTrack(f, 300, .01, 15); q, st, _ = cv2.calcOpticalFlowPyrLK(f, g, p, None, winSize=(21, 21), maxLevel=4); far.append(np.linalg.norm((q - p)[st[:, 0] == 1].reshape(-1, 2), axis=1))
        far = np.concatenate(far); return float(np.median(far)), float(np.percentile(far, 95))
    # Only the wobble: the film a camera without a rolling shutter would have made, just as shaky.
    said, mesh = steady(bent, .14, "fill", "only-wobble"); render(bent, mesh, OUT / "unbent.mp4"); want = OUT / "straight.mp4"; was, now = apart(want, bent), apart(want, OUT / "unbent.mp4"); b = shake(motion(OUT / "unbent.mp4"))
    check("only the wobble", now[0] < .25 * was[0] and now[1] < .25 * was[1] and b > .8 * a, f"points off against a film without wobble: usually {was[0]:.2f} -> {now[0]:.2f} px, worst 5 % {was[1]:.2f} -> {now[1]:.2f} px, shake {a:.2f} -> {b:.2f}")
    said, mesh = steady(bent, .14, "only-wobble"); over = render(bent, mesh, OUT / "unbent-cut.mp4"); check("only the wobble, cut", over < .5 and said["crop"] < .14, f"crop {said['crop']:.3f}, outside {over:.2f} px")
    # Only the shake: calmer, but the bending stays, so less calm than with both.
    said, mesh = steady(bent, .14, "only-shake"); over = render(bent, mesh, OUT / "only-shake.mp4"); b = shake(motion(OUT / "only-shake.mp4")); said, mesh = steady(bent, .14); render(bent, mesh, OUT / "both.mp4"); c = shake(motion(OUT / "both.mp4"))
    check("only the shake", over < .5 and c < b < .3 * a, f"shake {a:.2f} -> {b:.2f}, with both {c:.2f}")
    # Nothing cut: as calm, the picture keeps its size, and no more than allowed is missing at the edges.
    said, mesh = steady(bent, .14, "fill"); over = render(bent, mesh, OUT / "fill.mp4"); d = shake(motion(OUT / "fill.mp4")); size = float(np.median((mesh[:, 16, -1, 0] - mesh[:, 16, 0, 0])))
    check("nothing cut", d < .12 * a and abs(size - 1) < .02 and over <= .07 * 1280 + 1, f"shake {a:.2f} -> {d:.2f}, width {size:.3f}, missing at most {over:.0f} px")
    # Own movements: a slow pan stays where it was, the trembling goes.
    film("own", world, seconds=6, seed=5, pan=.25, tremor=.006, walk=0, roll=.004, grain=1); own = OUT / "own.mp4"; x = shake(motion(own)); far = {}
    for name, w in (("calmest", ()), ("own movements", ("follow",))):
        said, mesh = steady(own, .2, *w); render(own, mesh, OUT / "t.mp4"); far[name] = (shake(motion(OUT / "t.mp4")), float(np.abs(mesh[:, 16, 16] - .5).max() * 1280))
    check("own movements", far["own movements"][0] < .25 * x and far["own movements"][1] < far["calmest"][1], f"shake {x:.2f} -> " + ", ".join(f"{n}: {s:.2f}, up to {m:.0f} px away from the filmed path" for n, (s, m) in far.items()))

# ---------------------------------------------------------------- real films

def real(path):
    path = Path(path); name = path.stem; cap = cv2.VideoCapture(str(path)); fps = cap.get(5) or 30; short = OUT / f"{name}.mp4"
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", path, "-t", "15", "-an", "-c:v", "libx264", "-crf", "16", "-preset", "veryfast", "-pix_fmt", "yuv420p", short], check=True)
    a = shake(motion(short)); text = f"shake {a:.2f}"; best = None
    for crop in (.08, .14, .22):
        said, mesh = steady(short, crop, fps=fps); out = OUT / f"{name}-{int(crop*100):02d}.mp4"; over = render(short, mesh, out, fps); b = shake(motion(out)); best = b
        text += f" | crop {said['crop']:.3f} -> {b:.2f} ({100*(1-b/a):.0f} %)"
        if over >= .5: check(name + " borders", False, f"{over:.1f} px outside")
    vid = OUT / f"{name}-vidstab.mp4"; t = OUT / "t.trf"
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", short, "-vf", f"vidstabdetect=shakiness=8:accuracy=15:result={t}", "-f", "null", "-"], check=True)
    subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", short, "-vf", f"vidstabtransform=input={t}:smoothing={int(fps)}:optzoom=0:zoom=16:crop=black", "-c:v", "libx264", "-crf", "18", "-preset", "veryfast", vid], check=True)
    v = shake(motion(vid)); slices(name, short, OUT / f"{name}-14.mp4", vid); sheet(name, short, OUT / f"{name}-14.mp4")
    check(name, best < (.8 if name.startswith("QuickRotation") else .5) * a, text + f" | FFmpeg vidstab, zoom 16 %: {v:.2f} ({100*(1-v/a):.0f} %) | readout {said['readout']*1000:.1f} ms, lens {said['lens']:.2f}, followed {100*said['followed']:.0f} %")

if "--film" in sys.argv: world = scene(); film("shaky", world, seconds=6, grain=2); film("hd", world, seconds=3, W=1920, H=1080, grain=2); sys.exit()
build()
if "--real-only" not in sys.argv: made_up(); advanced()
for f in sys.argv[2:]:
    if not f.startswith("--"): real(f)
print("FAILED: " + ", ".join(failed) if failed else "ALL GOOD"); sys.exit(bool(failed))
