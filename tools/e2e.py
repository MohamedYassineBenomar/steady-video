#!/usr/bin/env python3
"""Uses the app on an emulator like a person, and measures the films it makes."""
import atexit, json, re, subprocess, sys, time, xml.etree.ElementTree as ET
from pathlib import Path
sys.path.insert(0, str(Path(__file__).parent))
import cv2, numpy as np
from measure import frames, motion, seam, shake

OUT = Path("e2e-out"); OUT.mkdir(exist_ok=True); APP = "app.steadyvideo"; ALBUM = "/sdcard/Movies/Steady Video"; failed = []

def run(*a): return subprocess.run(a, check=True, capture_output=True, text=True).stdout
def adb(*a, binary=False):
    r = subprocess.run(["adb", *a], capture_output=True, timeout=180); return r.stdout if binary else r.stdout.decode(errors="replace")
def shell(c): return adb("shell", c)
def shot(name): (OUT / f"{name}.png").write_bytes(adb("exec-out", "screencap", "-p", binary=True))
def check(name, ok, text=""):
    print(("ok    " if ok else "FAIL  ") + name + (": " + text if text else ""), flush=True)
    if not ok: failed.append(name); shot("fail-" + re.sub(r"\W+", "-", name))
def log(): return adb("logcat", "-d", "-s", "Steady")
atexit.register(lambda: ((OUT / "log.txt").write_text(adb("logcat", "-d")[-600000:]), (OUT / "crash.txt").write_text(adb("logcat", "-d", "-b", "crash")), (OUT / "stuck.txt").write_text(shell("dumpsys dropbox --print data_app_anr")[-900000:])))

def nodes():
    shell("rm -f /sdcard/ui.xml; uiautomator dump /sdcard/ui.xml")
    try: root = ET.fromstring(adb("exec-out", "cat", "/sdcard/ui.xml"))
    except ET.ParseError: return []
    return [(n.get("text") or n.get("content-desc") or "", list(map(int, re.findall(r"\d+", n.get("bounds"))))) for n in root.iter("node")]
def find(pattern, wait=40):
    end = time.time() + wait
    while time.time() < end:
        for text, box in nodes():
            if text and re.search(pattern, text): return text, box
        time.sleep(1)
def tap(pattern, wait=40):
    hit = find(pattern, wait)
    if hit: x1, y1, x2, y2 = hit[1]; shell(f"input tap {(x1 + x2) // 2} {(y1 + y2) // 2}")
    else: check("tap " + pattern, False, str([t for t, _ in nodes() if t][:25]))
    return hit

def about(path):
    d = json.loads(run("ffprobe", "-v", "error", "-show_streams", "-show_format", "-count_packets", "-of", "json", str(path)))
    v = next(s for s in d["streams"] if s["codec_type"] == "video"); a = [s for s in d["streams"] if s["codec_type"] == "audio"]
    turn = next((int(x["rotation"]) for x in v.get("side_data_list", []) if "rotation" in x), 0)
    return dict(size=(v["width"], v["height"]), codec=v["codec_name"], frames=int(v["nb_read_packets"]), turn=turn % 360, seconds=float(d["format"]["duration"]), rate=int(d["format"]["bit_rate"]),
                colour="/".join(v.get(k, "?") for k in ("color_range", "color_space", "color_transfer")), sound=sound(path) if a else None)
def sound(path): return subprocess.run(["ffmpeg", "-v", "error", "-i", str(path), "-map", "0:a", "-c", "copy", "-f", "data", "-"], capture_output=True).stdout

def films(): return [x.strip() for x in shell(f"ls -t '{ALBUM}' 2>/dev/null").splitlines() if x.strip()]  # the newest first
def ids(): return dict(reversed(x) for x in re.findall(r"_id=(\d+), _display_name=([^\n\r,]+)", shell("content query --uri content://media/external/video/media --projection _id:_display_name")))
def put(path):
    adb("push", str(path), f"/sdcard/Movies/{path.name}")
    if API < 30: shell(f"am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file:///sdcard/Movies/{path.name}")
    else: shell("content call --uri content://media --method scan_volume --arg external_primary")
    for _ in range(30):
        if path.name in ids(): return
        time.sleep(1)
    sys.exit(f"{path.name} did not get into the gallery")
def share(name):
    shell(f"am start -W -a android.intent.action.SEND -t video/mp4 -d content://media/external/video/media/{ids()[name]} --eu android.intent.extra.STREAM content://media/external/video/media/{ids()[name]} --grant-read-uri-permission -n {APP}/.MainActivity")
def wait_done(times, wait=420):
    end = time.time() + wait
    while time.time() < end:
        l = log()
        if len(re.findall(r"done in (\d+) ms", l)) >= times: return re.findall(r"done in .*", l)[-1]
        if len(re.findall("failed", l)) > wait_done.failed: wait_done.failed += 1; return None
        time.sleep(1)

wait_done.failed = 0

# ---------------------------------------------------------------- before and after at the same time
def grey(f): return cv2.cvtColor(f, cv2.COLOR_BGR2GRAY)
def screen(name): shot(name); return grey(cv2.imread(str(OUT / f"{name}.png")))
def boxes(): return {text: box for text, box in nodes() if text}
def moment(seen, box, path, x0=.15, x1=.85):
    """Which picture of the film is shown in that part of the screen."""
    l, t, r, b = box; w, h = r - l, b - t; part = (slice(int(h * .2), int(h * .85)), slice(int(w * x0), int(w * x1)))
    here = seen[t:b, l:r][part].astype(float); d = [float(np.abs(cv2.resize(grey(f), (w, h), interpolation=cv2.INTER_AREA)[part] - here).mean()) for f in frames(path)]
    k = int(np.argmin(d)); return k, round(d[k], 1)
def ticks(since=0):
    """What the two players said about themselves: when, where, how far apart, how fast."""
    return [tuple(map(float, x)) for x in re.findall(r"(\d+\.\d+) .*compare: at (\d+), ahead (-?\d+), speed ([\d.]+)", adb("logcat", "-d", "-v", "epoch", "-s", "Steady"))][since:]
def compare(name, source, made, press, pictures=1, ms=40, open=True):
    """Opens the comparison, stops it with a tap on the picture at [press], and looks whether both show the same moment, at most [pictures] apart."""
    begun = len(ticks()); open and tap("^Compare side by side$"); time.sleep(6); screen(f"{name}-playing"); shell("input tap %d %d" % press); time.sleep(3)
    at = boxes(); seen = screen(f"{name}-still"); a, b = at.get("Video before"), at.get("Video after")
    if not (a and b): check(f"{name}: both are there", False, str(list(at)[:20])); shell("input keyevent KEYCODE_BACK"); return None
    check(f"{name}: old on the left, new on the right", a[2] <= b[0] and abs(a[1] - b[1]) < 4 and a[2] - a[0] == b[2] - b[0], f"{a} {b} on {seen.shape[1]}x{seen.shape[0]}")
    (i, x), (j, y) = moment(seen, a, source), moment(seen, b, made); check(f"{name}: the same moment", abs(i - j) <= pictures and max(x, y) < 14, f"picture {i} (off by {x}) and {j} (off by {y})")
    t = ticks(begun); d = [abs(v[2]) for v in t[5:]]; check(f"{name}: together while playing", len(d) > 8 and np.median(d) < ms, f"apart by {np.median(d) if d else '?'} ms, {[int(v[2]) for v in t]}, speed {[round((w[1] - v[1]) / 1000 / (w[0] - v[0]), 2) for v, w in zip(t[4::6], t[10::6])]}")
    return a, b

def judge(name, source, wanted, limit=.3):
    """The film the app made, against the one it was made from."""
    found = films(); made = OUT / f"{name}.mp4"
    if found: adb("pull", f"{ALBUM}/{found[0]}", str(made))
    if not made.exists(): return check(name, False, f"no film: {found}")
    check(name + ": its name", bool(re.fullmatch(wanted + r"-steady( \(\d+\))?\.mp4", found[0])), found[0])
    a, b = about(source), about(made); was, now = a.pop("sound"), b.pop("sound"); x, y = shake(motion(source)), shake(motion(made))
    check(name + ": same film", b["size"] == a["size"] and abs(b["frames"] - a["frames"]) <= 1 and a["turn"] == b["turn"] and abs(a["seconds"] - b["seconds"]) < .15, f"{a} -> {b}")
    check(name + ": same sound", now and was.endswith(now) and len(now) > .97 * len(was), f"{len(was)} -> {len(now or '')} bytes")  # the inaudible start may be missing
    def tint(path, cut):
        """The average colour, and how colourful it is, of the part both films show."""
        small = []
        for f in frames(path): h, w = f.shape[:2]; y, x = int(h * cut), int(w * cut); small.append(cv2.resize(f[y:h - y, x:w - x], (32, 18), interpolation=cv2.INTER_AREA).astype(float))
        small = np.array(small); return np.append(small.mean((0, 1, 2)), [small.std((0, 1, 2)).mean(), (small.max(3) - small.min(3)).mean()])
    c, d = tint(source, .1), tint(made, .05); check(name + ": same colours", np.abs(c - d).max() < 4, f"{c.round(1)} -> {d.round(1)}")
    check(name + ": calm", y < limit * x, f"shake {x:.2f} -> {y:.2f} ({100 * (1 - y / x):.0f} % less)")

# ---------------------------------------------------------------- the test films
raw = OUT / "shaky.mp4"; wide, tall, broken, full = OUT / "holiday.mp4", OUT / "upright.mp4", OUT / "broken.mp4", OUT / "fullhd.mp4"
tone = ["-f", "lavfi", "-i", "sine=frequency=440:duration=6"]
run("ffmpeg", "-v", "error", "-y", "-i", str(raw), *tone, "-c:v", "copy", "-c:a", "aac", "-shortest", str(wide))
run("ffmpeg", "-v", "error", "-y", "-i", str(raw), *tone, "-c:v", "libx265", "-x265-params", "log-level=error", "-crf", "20", "-tag:v", "hvc1", "-pix_fmt", "yuv420p", "-c:a", "aac", "-shortest", str(OUT / "t.mp4"))
run("ffmpeg", "-v", "error", "-y", "-display_rotation", "90", "-i", str(OUT / "t.mp4"), "-c", "copy", str(tall)); (OUT / "t.mp4").unlink()
run("ffmpeg", "-v", "error", "-y", "-i", str(OUT / "hd.mp4"), *tone, "-c:v", "copy", "-c:a", "aac", "-shortest", str(full))
run("ffmpeg", "-v", "error", "-y", "-i", str(raw), "-t", "0.1", "-c:v", "libx264", str(broken))

for _ in range(6):
    r = subprocess.run(["adb", "install", "-r", sys.argv[1]], capture_output=True, text=True)
    if "Success" in r.stdout: break
    time.sleep(15)
else: sys.exit("the app could not be installed: " + r.stdout + r.stderr)
API = int(shell("getprop ro.build.version.sdk"))
shell("settings put global hide_error_dialogs 1; am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS; settings put system screen_off_timeout 1800000; logcat -G 8M; logcat -c; input keyevent KEYCODE_WAKEUP; wm dismiss-keyguard")
put(wide)

# ---------------------------------------------------------------- the way most people go
shell(f"am start -W -n {APP}/.MainActivity"); started = bool(find("^Choose a video$", 90)); check("start", started); shot("1-start")
if not started: sys.exit("the app is not on the screen")
if API >= 33: tap("^Choose a video$"); time.sleep(4); shot("2-picker")
if API >= 33 and tap(r"(?i)^(video|media|photo).*(taken|20\d\d)|holiday", 40):
    for _ in range(3):
        if find("^Make it steady$", 8): break
        if find(r"^(Add|Done|Select).*", 3): tap(r"^(Add|Done|Select).*", 3)
    check("picked", bool(find("^Make it steady$", 20))); time.sleep(3); shot("3-ready")
else: share(wide.name)
tap("^Strong$"); check("strength", bool(find("11% off", 10))); tap("^Normal$")
tap("^Make it steady$"); time.sleep(3); shot("4-question"); 
if API >= 33 and find("^Allow$", 8): tap("^Allow$")
time.sleep(4); shot("5-working")
said = wait_done(1); check("done", bool(said), str(said))
check("says what it did", bool(find(r"\d+% less shaking", 30))); time.sleep(2); shot("6-after"); tap("^Before$"); time.sleep(3); shot("7-before"); tap("^After$"); time.sleep(2)
judge("wide", wide, r"(\d{8}_\d{6}|holiday)")

# ---------------------------------------------------------------- shared from the gallery, upright, H.265, and the user leaves
put(tall); share(tall.name); tap("^Make it steady$", 60); time.sleep(3); shell("input keyevent KEYCODE_HOME")
said = wait_done(2); check("goes on in the background", bool(said), str(said)); time.sleep(2)
check("says that it is ready", "Your steady video is ready" in shell("dumpsys notification --noredact"))
def kill():
    """What phones do to an app that is out of sight."""
    for _ in range(20):
        shell(f"am kill {APP}"); time.sleep(1)
        if not shell(f"pidof {APP}").strip(): return True
    return False
def swipe_away():
    """Out of the list of recent apps."""
    for _ in range(3):
        tasks = re.findall(r"taskId=(\d+): " + APP, shell("am stack list"))
        for block in re.split(r"\n(?=\S)", shell("am stack list")):
            if APP in block: shell("am stack remove " + re.search(r"id=(\d+)", block)[1])
        for t in tasks: shell(f"am task remove {t}")
        time.sleep(1.5)
        if APP not in shell("am stack list"): return True
    print(shell("am stack list"), flush=True); return False
def message(name):
    """Taps the message that the video is ready."""
    shell("cmd statusbar expand-notifications"); time.sleep(2); shot(name); tap("^Your steady video is ready$")
judge("tall", tall, "upright"); check("the phone stops the app", kill()); message("message")
if compare("message-compare", tall, OUT / "tall.mp4", (300, 900), pictures=999, open=False): tap("^Close$"); check("closed", bool(find("^Share$", 20))); time.sleep(2); shot("8-upright")
shell("input keyevent KEYCODE_HOME"); time.sleep(2); check("stopped again", kill()); shell(f"am start -W -n {APP}/.MainActivity"); check("the result is still there", bool(find("^Compare side by side$", 30)))

# ---------------------------------------------------------------- another strength uses what is known already
tap("^Change$"); tap("^Strong$"); before = len(films()); tap("^Make it steady$"); time.sleep(2); shell("input keyevent KEYCODE_HOME"); time.sleep(1); check("swiped away", swipe_away())
said = wait_done(3); check("another strength", bool(said) and len(films()) == before + 1, f"{said} {films()}"); time.sleep(3); check("the phone stops the app again", kill()); shell(f"rm /sdcard/Movies/{tall.name}"); message("message-2")  # the film as it was is gone, too
adb("pull", f"{ALBUM}/{films()[0]}", str(OUT / "strong.mp4")); hit = compare("message-swiped", tall, OUT / "strong.mp4", (300, 900), pictures=999, open=False); check("compares with the copy", "recalled, before: file" in log(), " | ".join(re.findall(r"(?:before|recalled).*", log())))
if hit: tap("^Close$"); tap("^Change$"); check("the copy can be changed too", bool(find("^Make it steady$", 20)))

# ---------------------------------------------------------------- cancel, and a film that is too short
share(wide.name); tap("^Make it steady$", 60); time.sleep(1.5); before = len(films()); tap("^Cancel$", 20)
check("cancel", bool(find("^Make it steady$", 40)) and len(films()) <= before and "pending" not in " ".join(shell(f"ls -a '{ALBUM}'").split()), shell(f"ls -a '{ALBUM}'").replace("\n", " "))
put(broken); share(broken.name); tap("^Make it steady$", 60); check("too short", bool(find("too short", 60))); wait_done.failed += 1; shot("9-short")

# ---------------------------------------------------------------- the size most phones film in
put(full); share(full.name); tap("^Make it steady$", 60); said = wait_done(4); check("Full HD", bool(said), str(said)); judge("full", full, "fullhd")

# ---------------------------------------------------------------- the advanced options
def scale(source, made):
    """How much larger things are in the new film."""
    out = []
    for a, b in list(zip(frames(source), frames(made)))[5::20]:
        a, b = (cv2.cvtColor(cv2.resize(x, (640, 360)), cv2.COLOR_BGR2GRAY) for x in (a, b)); p = cv2.goodFeaturesToTrack(a, 400, .005, 12); q, st, _ = cv2.calcOpticalFlowPyrLK(a, b, p, None, winSize=(31, 31), maxLevel=5)
        m, _ = cv2.estimateAffinePartial2D(p[st[:, 0] == 1], q[st[:, 0] == 1], ransacReprojThreshold=2)
        if m is not None: out.append(np.hypot(m[0, 0], m[1, 0]))
    return float(np.median(out))
def rim(path):
    """How much detail the outer 3 % show, against the middle: black, smeared or blurred edges have none."""
    out = []
    for f in list(frames(path))[::10]:
        g = np.abs(cv2.Laplacian(cv2.cvtColor(f, cv2.COLOR_BGR2GRAY), cv2.CV_32F)); h, w = g.shape; e = int(h * .03); out.append(np.concatenate([g[2:e].ravel(), g[-e:-2].ravel(), g[:, 2:e].ravel(), g[:, -e:-2].ravel()]).mean() / g[h // 4:-h // 4, w // 4:-w // 4].mean())
    return float(np.mean(out))
def look(name, source, made):
    """Six moments before and after, to look at."""
    a, b = list(frames(source)), list(frames(made)); k = np.linspace(0, min(len(a), len(b)) - 1, 6).astype(int)
    cv2.imwrite(str(OUT / f"look-{name}.jpg"), np.concatenate([np.concatenate([cv2.resize(x[i], (800, 800 * x[i].shape[0] // x[i].shape[1])) for x in (a, b)], 1) for i in k]), [1, 90])
def options(*taps):
    tap("^Advanced options$"); time.sleep(1.5)
    for t in taps: tap(t); time.sleep(.7)
def made(name): path = OUT / f"{name}.mp4"; adb("pull", f"{ALBUM}/{films()[0]}", str(path)); return path

share(wide.name); find("^Advanced options$", 60); options("^Reset$", "^Don't cut$"); shot("10-options"); shell("input swipe 540 1700 540 700 300"); time.sleep(1); shot("11-options-below"); tap("^Done$"); check("says that nothing is cut", bool(find("Nothing is cut", 10)))
tap("^Make it steady$"); said = wait_done(5); check("nothing cut", bool(said), str(said)); find("^Compare side by side$", 20); shot("12-filled"); judge("filled", wide, "holiday"); f = OUT / "filled.mp4"
if f.exists(): look("filled", wide, f); z, r, r0 = scale(wide, f), rim(f), rim(wide); check("filled: same size, edges with detail", abs(z - 1) < .01 and r > .6 * r0, f"things are {z:.3f} times as large (cut: {scale(wide, OUT / 'wide.mp4'):.3f}), detail at the edges {r0:.2f} -> {r:.2f}")

tap("^Change$"); options("^Reset$", "^Only wobble$"); shell("input swipe 540 1700 540 700 300"); time.sleep(1); tap("^Sharper picture$"); tap("^Best quality$"); shot("14-options-wobble"); tap("^Done$"); tap("^Make it steady$"); said = wait_done(6)
check("only the wobble", bool(said) and bool(find("^Wobble corrected$", 30)), str(said)); shot("15-wobble"); w = made("wobble"); x, y = shake(motion(wide)), shake(motion(w)); check("still shakes as before", y > .7 * x, f"{x:.2f} -> {y:.2f}"); check("best quality", about(w)["rate"] > 1.3 * about(OUT / "wide.mp4")["rate"], f"{about(OUT / 'wide.mp4')['rate']} -> {about(w)['rate']}"); look("wobble", wide, w)

real = sorted(Path("films").glob("Regular-18*")) if Path("films").exists() else []
if real:
    street = OUT / "street.mp4"; run("ffmpeg", "-v", "error", "-y", "-i", str(real[0]), "-t", "8", "-an", "-c:v", "libx264", "-crf", "17", "-pix_fmt", "yuv420p", str(street)); put(street); share(street.name); find("^Advanced options$", 60); options("^Reset$", "^Don't cut$"); shell("input swipe 540 1700 540 700 300"); time.sleep(1); tap("^Done$"); tap("^Make it steady$")
    said = wait_done(7); check("a real film with nothing cut", bool(said), str(said))
    if said: m = made("street-filled"); look("street", street, m); x, y = shake(motion(street)), shake(motion(m)); check("real: calm", y < .2 * x, f"shake {x:.2f} -> {y:.2f}, size {scale(street, m):.3f}, detail at the edges {rim(street):.2f} -> {rim(m):.2f}"); find("^Share$", 20); shot("16-street"); compare("compare-street", street, m, (600, 450), ms=100); tap("^Close$")
else: print("no real film here", flush=True)

pale = OUT / "pale.mp4"; run("ffmpeg", "-v", "error", "-y", "-i", str(wide), "-vf", "eq=contrast=0.25", "-c:v", "libx264", "-crf", "12", "-pix_fmt", "yuv420p", "-c:a", "copy", str(pale)); put(pale); share(pale.name); find("^Advanced options$", 60); options("^Reset$", "^Don't cut$"); shell("input swipe 540 1700 540 700 300"); time.sleep(1); tap("^Done$"); n = len(re.findall(r"done in (\d+) ms", log())); tap("^Make it steady$")
said = wait_done(n + 1); check("a pale film with nothing cut", bool(said), str(said)); m = made("pale-filled"); d = seam(pale, m); check("no line in the first picture", len(d) > 1 and min(d) > -5, str([round(x, 1) for x in d]))

# ---------------------------------------------------------------- compare: a film in which every picture can be told from the next, also when it is calm
clock = OUT / "clock.mp4"; run("ffmpeg", "-v", "error", "-y", "-i", str(wide), "-f", "lavfi", "-i", "color=white:s=80x300:r=30:d=8", "-filter_complex", "[0:v][1:v]overlay=x='200+t*130':y=210:shortest=0:eof_action=pass,trim=duration=6", "-c:v", "libx264", "-crf", "14", "-pix_fmt", "yuv420p", "-c:a", "copy", str(clock)); put(clock); share(clock.name); find("^Advanced options$", 60); options("^Reset$"); shell("input swipe 540 1700 540 700 300"); time.sleep(1); tap("^Done$"); n = len(re.findall(r"done in (\d+) ms", log())); tap("^Make it steady$")
said = wait_done(n + 1); check("a film with a clock", bool(said), str(said)); m = made("clock-steady"); hit = compare("compare", clock, m, (600, 450))
if hit:
    tap("^One picture$"); time.sleep(1); at = boxes(); l, t, r, b = at.get("Video after") or at["Video before"]; y = (t + b) // 2; check("one picture is larger", r - l > 1.1 * (hit[1][2] - hit[1][0]), f"{hit[1][2] - hit[1][0]} -> {r - l}")
    shell(f"input swipe {(l + r) // 2} {y} {int(l + .7 * (r - l))} {y} 800"); time.sleep(1.5); seen = screen("compare-one"); (i, x), (j, z) = moment(seen, (l, t, r, b), clock, .05, .62), moment(seen, (l, t, r, b), m, .76, .95)
    check("one picture: old left of the line, new right of it", x < 14 and z < 14, f"picture {i} (off by {x}) and {j} (off by {z})")
    tap("^¼×$"); n = len(ticks()); tap("^Play$"); time.sleep(6); v = ticks(n); pace = float(np.median([(b[1] - a[1]) / 1000 / (b[0] - a[0]) for a, b in zip(v, v[5:])])) if len(v) > 12 else 0; check("quarter speed", .2 < pace < .3, f"{pace:.2f} of the normal speed, apart by {[int(x[2]) for x in v]} ms")
    shell(f"input tap {(l + r) // 2} {t + 60}"); time.sleep(2); tap("^1×$"); tap("^Side by side$"); tap("^Play$"); time.sleep(2); shell("input keyevent KEYCODE_HOME"); time.sleep(3); n = len(ticks()); time.sleep(2); check("silent when out of sight", len(ticks()) == n)
    shell(f"am start -W -n {APP}/.MainActivity"); time.sleep(12); v = ticks(n); round_ = [b[1] < a[1] for a, b in zip(v, v[1:])]; check("goes on after coming back, again and again", len(v) > 15 and any(round_) and np.median([abs(x[2]) for x in v]) < 40, f"at {[int(x[1]) for x in v]}, apart by {[int(x[2]) for x in v]} ms"); shot("compare-again")
    shell("input tap 600 450"); time.sleep(2); tap("^Close$"); check("back to the result", bool(find("^Share$", 20))); shot("compare-closed")

check("no crash", APP not in adb("logcat", "-d", "-b", "crash")); check("never stuck", f"ANR in {APP}" not in adb("logcat", "-d"))
print("FAILED: " + ", ".join(failed) if failed else "ALL GOOD"); sys.exit(bool(failed))
