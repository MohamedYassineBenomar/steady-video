"""How much does a film shake? Measured with OpenCV, without any of the app's own code."""
import cv2, numpy as np

def frames(path, limit=10**9):
    cap = cv2.VideoCapture(str(path)); n = 0
    while n < limit:
        ok, f = cap.read()
        if not ok: break
        n += 1; yield f

def motion(path, limit=10**9):
    """Turn and shift of every picture against the one before, in pixels of a 640 wide picture, seen from its middle."""
    out, old = [], None
    for f in frames(path, limit):
        k = 640 / max(f.shape[:2]); g = cv2.cvtColor(cv2.resize(f, None, fx=k, fy=k, interpolation=cv2.INTER_AREA), cv2.COLOR_BGR2GRAY)
        if old is not None:
            p = cv2.goodFeaturesToTrack(old, 400, 0.005, 12); m = None
            if p is not None and len(p) > 8:
                q, st, _ = cv2.calcOpticalFlowPyrLK(old, g, p, None, winSize=(21, 21), maxLevel=4); ok = st[:, 0] == 1
                h, w = g.shape; mid = np.array([w / 2, h / 2], np.float32)
                if ok.sum() > 8: m, _ = cv2.estimateAffinePartial2D(p[ok] - mid, q[ok] - mid, ransacReprojThreshold=1.5, maxIters=3000)
            out.append([m[0, 2], m[1, 2], np.arctan2(m[1, 0], m[0, 0]) * 200] if m is not None else [np.nan] * 3)
        old = g
    return np.array(out)

def shake(m):
    """RMS of the sudden changes of movement: what the eye sees as shaking. The worst 1 % is left out (cuts, lost pictures)."""
    d = np.linalg.norm(np.diff(m, axis=0), axis=1); d = d[~np.isnan(d)]; d = np.sort(d)[:max(1, int(len(d) * .99))]
    return float(np.sqrt((d ** 2).mean()))

def seam(source, made):
    """How much darker the first new picture is just inside the edge of the filmed one than further in, both against the filmed one: a line there is well below 0."""
    a, b = [cv2.cvtColor(next(frames(p, 1)), cv2.COLOR_BGR2GRAY) for p in (source, made)]; h, w = a.shape; k = h / 360
    p = cv2.goodFeaturesToTrack(a, 800, .005, 8); q, st, _ = cv2.calcOpticalFlowPyrLK(a, b, p, None, winSize=(31, 31), maxLevel=5); ok = st[:, 0] == 1
    m, _ = cv2.findHomography(p[ok], q[ok], cv2.RANSAC, 2.)
    diff = b.astype(float) - cv2.warpPerspective(a, m, (w, h), flags=cv2.INTER_CUBIC)
    y, x = np.mgrid[:h, :w].astype(np.float32); x, y = cv2.perspectiveTransform(np.dstack([x, y]), np.linalg.inv(m)).transpose(2, 0, 1) / k
    sides = [x, w / k - 1 - x, y, h / k - 1 - y]; out = []
    for i, d in enumerate(sides):
        far = np.min([s for j, s in enumerate(sides) if j != i], 0) > 30; calm = diff[far & (d > 12) & (d < 25)]
        rings = [diff[far & (d >= r) & (d < r + 1)] for r in range(2, 10)]
        if min(len(r) for r in rings) > .4 * min(h, w): out.append(float(min(r.mean() for r in rings) - calm.mean()))
    return out
