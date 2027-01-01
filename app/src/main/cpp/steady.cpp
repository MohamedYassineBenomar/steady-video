#include "steady.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace steady {
namespace {

// ---------------------------------------------------------------- rotations

Vec operator+(Vec a, Vec b) { return {a.x + b.x, a.y + b.y, a.z + b.z}; }
Vec operator-(Vec a, Vec b) { return {a.x - b.x, a.y - b.y, a.z - b.z}; }
Vec operator*(Vec a, double s) { return {a.x * s, a.y * s, a.z * s}; }
double dot(Vec a, Vec b) { return a.x * b.x + a.y * b.y + a.z * b.z; }
Vec cross(Vec a, Vec b) { return {a.y * b.z - a.z * b.y, a.z * b.x - a.x * b.z, a.x * b.y - a.y * b.x}; }

Turn turnOf(Vec v) {
    const double angle = std::sqrt(dot(v, v));
    const double s = angle < 1e-9 ? 0.5 : std::sin(angle / 2) / angle;
    return {std::cos(angle / 2), v.x * s, v.y * s, v.z * s};
}
Vec vecOf(Turn q) {
    if (q.w < 0) q = {-q.w, -q.x, -q.y, -q.z};
    const double s = std::sqrt(q.x * q.x + q.y * q.y + q.z * q.z);
    const double k = s < 1e-9 ? 2 : 2 * std::atan2(s, q.w) / s;
    return {q.x * k, q.y * k, q.z * k};
}
Turn operator*(Turn a, Turn b) {
    return {a.w * b.w - a.x * b.x - a.y * b.y - a.z * b.z, a.w * b.x + a.x * b.w + a.y * b.z - a.z * b.y,
            a.w * b.y - a.x * b.z + a.y * b.w + a.z * b.x, a.w * b.z + a.x * b.y - a.y * b.x + a.z * b.w};
}
Turn back(Turn q) { return {q.w, -q.x, -q.y, -q.z}; }

struct Matrix {
    double m[9];
    explicit Matrix(Turn q) {
        const double x = q.x, y = q.y, z = q.z, w = q.w;
        const double v[9] = {1 - 2 * (y * y + z * z), 2 * (x * y - w * z), 2 * (x * z + w * y),
                             2 * (x * y + w * z), 1 - 2 * (x * x + z * z), 2 * (y * z - w * x),
                             2 * (x * z - w * y), 2 * (y * z + w * x), 1 - 2 * (x * x + y * y)};
        std::memcpy(m, v, sizeof m);
    }
    Vec operator*(Vec v) const {
        return {m[0] * v.x + m[1] * v.y + m[2] * v.z, m[3] * v.x + m[4] * v.y + m[5] * v.z, m[6] * v.x + m[7] * v.y + m[8] * v.z};
    }
};

// The small rotation v applied to p, good to the second order.
Vec nudge(Vec v, Vec p) {
    const Vec once = cross(v, p);
    return p + once + cross(v, once) * 0.5;
}

// ---------------------------------------------------------------- pictures

// Half the size, smoothed with 1 4 6 4 1.
void halve(const Grey& a, Grey& b) {
    b.size(a.w / 2, a.h / 2);
    std::vector<uint16_t> line(a.w + 4);
    for (int y = 0; y < b.h; y++) {
        const uint8_t *r0 = a.row(2 * y - 2) - 2, *r1 = a.row(2 * y - 1) - 2, *r2 = a.row(2 * y) - 2,
                      *r3 = a.row(2 * y + 1) - 2, *r4 = a.row(2 * y + 2) - 2;
        for (int x = 0; x < a.w + 4; x++) line[x] = (uint16_t)(r0[x] + 4 * r1[x] + 6 * r2[x] + 4 * r3[x] + r4[x]);
        uint8_t* out = b.row(y);
        const uint16_t* t = line.data();
        for (int x = 0; x < b.w; x++, t += 2) out[x] = (uint8_t)((t[0] + 4 * t[1] + 6 * t[2] + 4 * t[3] + t[4] + 128) >> 8);
    }
    b.pad();
}

constexpr int HALF = 7, SIDE = 2 * HALF + 1, AREA = SIDE * SIDE, WIDE = SIDE + 2;

// A square of side*side values around (x, y), read between the pixels.
void square(const Grey& g, float x, float y, int half, float* out) {
    const int ix = (int)std::floor(x), iy = (int)std::floor(y), side = 2 * half + 1;
    const float a = x - ix, b = y - iy;
    const float w00 = (1 - a) * (1 - b), w01 = a * (1 - b), w10 = (1 - a) * b, w11 = a * b;
    for (int j = 0; j < side; j++, out += side) {
        const uint8_t *p = g.row(iy - half + j) + ix - half, *q = p + g.stride;
        for (int i = 0; i < side; i++) out[i] = w00 * p[i] + w01 * p[i + 1] + w10 * q[i] + w11 * q[i + 1];
    }
}

bool inside(const Grey& g, float x, float y) { return x >= -2 && y >= -2 && x <= g.w + 1 && y <= g.h + 1; }

// The shift of the whole picture after a wild jump, found by trying them all on the smallest picture.
void jump(const Grey& a, const Grey& b, float& bx, float& by) {
    const int reachX = a.w / 3, reachY = a.h / 3;
    double best = 1e18;
    for (int dy = -reachY; dy <= reachY; dy++)
        for (int dx = -reachX; dx <= reachX; dx++) {
            const int x0 = std::max(0, -dx), x1 = std::min(a.w, a.w - dx), y0 = std::max(0, -dy), y1 = std::min(a.h, a.h - dy);
            int64_t sum = 0, square = 0;
            for (int y = y0; y < y1; y++) {
                const uint8_t *p = a.row(y), *q = b.row(y + dy) + dx;
                int s = 0, t = 0;
                for (int x = x0; x < x1; x++) { const int d = p[x] - q[x]; s += d; t += d * d; }
                sum += s; square += t;
            }
            const double n = (double)(x1 - x0) * (y1 - y0), mean = sum / n, value = square / n - mean * mean;
            if (value < best) { best = value; bx = (float)dx; by = (float)dy; }
        }
}

// Lucas-Kanade from the smallest picture to the largest, starting from a shift of (dx, dy) there. Brightness changes
// do not matter.
bool follow(const Grey* from, const Grey* to, int levels, float x, float y, float dx, float dy, float& ox, float& oy) {
    float wide[WIDE * WIDE], old[AREA], gx[AREA], gy[AREA], now[AREA];
    for (int l = levels - 1; l >= 0; l--) {
        const float scale = 1.0f / (float)(1 << l), px = x * scale, py = y * scale;
        if (l < levels - 1) { dx *= 2; dy *= 2; }
        square(from[l], px, py, HALF + 1, wide);
        float mx = 0, my = 0;
        for (int j = 0; j < SIDE; j++) {
            const float* c = wide + (j + 1) * WIDE + 1;
            for (int i = 0; i < SIDE; i++) {
                const int k = j * SIDE + i;
                old[k] = c[i];
                gx[k] = (c[i + 1] - c[i - 1]) * 0.5f;
                gy[k] = (c[i + WIDE] - c[i - WIDE]) * 0.5f;
                mx += gx[k]; my += gy[k];
            }
        }
        mx /= AREA; my /= AREA;
        float xx = 0, xy = 0, yy = 0;
        for (int k = 0; k < AREA; k++) {
            gx[k] -= mx; gy[k] -= my;
            xx += gx[k] * gx[k]; xy += gx[k] * gy[k]; yy += gy[k] * gy[k];
        }
        const float det = xx * yy - xy * xy;
        if (det < 1e-3f * (xx + yy) * (xx + yy) || xx + yy < AREA * 0.2f) {
            if (l > 0) continue;
            return false;
        }
        for (int turn = 0; turn < 12; turn++) {
            if (!inside(to[l], px + dx, py + dy)) return false;
            square(to[l], px + dx, py + dy, HALF, now);
            float bx = 0, by = 0;
            for (int k = 0; k < AREA; k++) { const float e = old[k] - now[k]; bx += e * gx[k]; by += e * gy[k]; }
            const float sx = (yy * bx - xy * by) / det, sy = (xx * by - xy * bx) / det;
            dx += sx; dy += sy;
            if (sx * sx + sy * sy < (l ? 9e-4f : 1e-4f)) break;
        }
    }
    ox = x + dx; oy = y + dy;
    if (ox < 0 || oy < 0 || ox > to[0].w - 1 || oy > to[0].h - 1) return false;
    // Does it still look the same?
    square(to[0], ox, oy, HALF, now);
    float ma = 0, mb = 0;
    for (int k = 0; k < AREA; k++) { ma += old[k]; mb += now[k]; }
    ma /= AREA; mb /= AREA;
    float aa = 0, ab = 0, bb = 0;
    for (int k = 0; k < AREA; k++) {
        const float a = old[k] - ma, b = now[k] - mb;
        aa += a * a; ab += a * b; bb += b * b;
    }
    return ab > 0.75f * std::sqrt(aa * bb);
}

// ---------------------------------------------------------------- one turn from many points

struct Spot { double x, y; };
constexpr double SHARP = 0.002;                              // about one pixel of the small picture
constexpr double UNIT = 1 / 50000.0;

// Solves the 4x4 system h*d = g.
bool solve4(double h[4][4], double g[4], double d[4]) {
    double l[4][4] = {};
    for (int i = 0; i < 4; i++)
        for (int j = 0; j <= i; j++) {
            double s = h[i][j];
            for (int k = 0; k < j; k++) s -= l[i][k] * l[j][k];
            if (i == j) { if (s <= 1e-18) return false; l[i][i] = std::sqrt(s); }
            else l[i][j] = s / l[j][j];
        }
    for (int i = 0; i < 4; i++) { double s = g[i]; for (int k = 0; k < i; k++) s -= l[i][k] * d[k]; d[i] = s / l[i][i]; }
    for (int i = 3; i >= 0; i--) { double s = d[i]; for (int k = i + 1; k < 4; k++) s -= l[k][i] * d[k]; d[i] = s / l[i][i]; }
    return true;
}

// Improves the turn (and the zoom) that takes the spots a to b. Spots that move on their own count less and less
// as `wide` shrinks to `narrow`. Gives back how badly the spots fit: 0 is perfect, 1 is not at all.
double improve(const Spot* a, const Spot* b, int n, double lens, double wide, double narrow, int rounds, Vec& turn, double& zoom) {
    Turn q = turnOf(turn);
    double cost = 1;
    for (int round = 0; round < rounds; round++) {
        const double sigma = std::max(narrow, wide * std::pow(0.5, round)) / lens, s2 = sigma * sigma;
        const Matrix m(back(q));
        double h[4][4] = {}, g[4] = {}, d[4], total = 0, bad = 0;
        for (int i = 0; i < n; i++) {
            const Vec p = m * Vec{a[i].x, a[i].y, 1};
            const double x = p.x / p.z, y = p.y / p.z, k = 1 + zoom;
            const double ex = b[i].x - k * x, ey = b[i].y - k * y, e2 = ex * ex + ey * ey;
            const double keep = s2 / (s2 + e2), w = keep * keep;
            bad += 1 - keep; total += w;
            const double jx[4] = {k * x * y, -k * (1 + x * x), k * y, x}, jy[4] = {k * (1 + y * y), -k * x * y, -k * x, y};
            for (int r = 0; r < 4; r++) {
                g[r] += w * (jx[r] * ex + jy[r] * ey);
                for (int c = 0; c <= r; c++) h[r][c] += w * (jx[r] * jx[c] + jy[r] * jy[c]);
            }
        }
        cost = n ? bad / n : 1;
        for (int r = 0; r < 3; r++) h[r][r] += 1e-6 * total + 1e-12;
        h[3][3] += 1e-3 * total + 1e-12;
        g[3] -= 1e-3 * total * zoom;
        if (!solve4(h, g, d)) break;
        q = q * turnOf({d[0], d[1], d[2]});
        zoom += d[3];
    }
    turn = vecOf(q);
    return cost;
}

double median(std::vector<double> v) {
    if (v.empty()) return 0;
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2];
}

// Where the camera points shortly before and after the middle of a picture: a piece of the smooth curve (a cubic
// spline) through all pictures.
struct Bend {
    Vec b, c, later, sooner;
    Vec at(double t) const { return b * t + c * (t * t) + (t > 0 ? later : sooner) * (t * t * t); }
};

// The curves of the pictures from..to.
std::vector<Bend> bendsOf(const std::vector<Vec>& turn, const std::vector<double>& time, int from, int to) {
    std::vector<Bend> out(to - from + 1);
    const int a = std::max(0, from - 10), b = std::min((int)turn.size(), to + 10), n = b - a + 1;  // pictures a..b
    if (n < 3) return out;
    std::vector<double> h(n - 1), k(n, 0);
    std::vector<Vec> speed(n - 1), m(n);                     // m: the second derivative at every picture, 0 at both ends
    for (int i = 0; i + 1 < n; i++) { h[i] = std::max(1e-3, time[a + i + 1] - time[a + i]); speed[i] = turn[a + i] * (1 / h[i]); }
    for (int i = 1; i + 1 < n; i++) {
        const double d = 2 * (h[i - 1] + h[i]) - h[i - 1] * k[i - 1];
        k[i] = h[i] / d;
        m[i] = ((speed[i] - speed[i - 1]) * 6 - m[i - 1] * h[i - 1]) * (1 / d);
    }
    for (int i = n - 2; i > 0; i--) m[i] = m[i] - m[i + 1] * k[i];
    for (int i = from; i <= to; i++) {
        const int j = i - a, q = std::min(j, n - 2), p = std::max(0, j - 1);
        Bend& x = out[i - from];
        x.b = j < n - 1 ? speed[q] - (m[q] * 2 + m[q + 1]) * (h[q] / 6) : speed[p] + (m[p] + m[p + 1] * 2) * (h[p] / 6);
        x.c = m[j] * 0.5;
        if (j < n - 1) x.later = (m[j + 1] - m[j]) * (1 / (6 * h[j]));
        if (j > 0) x.sooner = (m[j] - m[j - 1]) * (1 / (6 * h[j - 1]));
    }
    return out;
}

}  // namespace

// ================================================================ Grey, Tracker

void Grey::size(int width, int height) {
    if (w == width && h == height) return;
    w = width; h = height; stride = w + 2 * PAD;
    data.assign((size_t)stride * (h + 2 * PAD), 0);
}

void Grey::pad() {
    for (int y = 0; y < h; y++) {
        uint8_t* r = row(y);
        std::memset(r - PAD, r[0], PAD);
        std::memset(r + w, r[w - 1], PAD);
    }
    for (int y = 1; y <= PAD; y++) {
        std::memcpy(row(-y) - PAD, row(0) - PAD, stride);
        std::memcpy(row(h - 1 + y) - PAD, row(h - 1) - PAD, stride);
    }
}

// The two best corners of every cell, so that the points cover the whole picture.
void Tracker::corners(const Grey& g, std::vector<float>& places) {
    const int w = g.w, h = g.h, n = w * h;
    xx_.assign(n, 0); xy_.assign(n, 0); yy_.assign(n, 0); score_.assign(n, 0);
    for (int y = 0; y < h; y++) {
        const uint8_t *r = g.row(y), *up = g.row(y - 1), *down = g.row(y + 1);
        float *xx = &xx_[y * w], *xy = &xy_[y * w], *yy = &yy_[y * w];
        for (int x = 0; x < w; x++) {
            const float gx = (r[x + 1] - r[x - 1]) * 0.5f, gy = (down[x] - up[x]) * 0.5f;
            xx[x] = gx * gx; xy[x] = gx * gy; yy[x] = gy * gy;
        }
    }
    const int edge = 5;
    std::vector<float> a(w), b(w), c(w);
    for (int y = edge; y < h - edge; y++) {
        std::fill(a.begin(), a.end(), 0.0f); std::fill(b.begin(), b.end(), 0.0f); std::fill(c.begin(), c.end(), 0.0f);
        for (int k = -2; k <= 2; k++) {
            const float *xx = &xx_[(y + k) * w], *xy = &xy_[(y + k) * w], *yy = &yy_[(y + k) * w];
            for (int x = 0; x < w; x++) { a[x] += xx[x]; b[x] += xy[x]; c[x] += yy[x]; }
        }
        float* s = &score_[y * w];
        for (int x = edge; x < w - edge; x++) {
            const float p = (a[x - 2] + a[x - 1] + a[x] + a[x + 1] + a[x + 2]) * 0.02f;
            const float q = (b[x - 2] + b[x - 1] + b[x] + b[x + 1] + b[x + 2]) * 0.04f;
            const float r = (c[x - 2] + c[x - 1] + c[x] + c[x + 1] + c[x + 2]) * 0.02f;
            s[x] = p + r - std::sqrt((p - r) * (p - r) + q * q);
        }
    }
    const int cell = std::max(8, std::max(w, h) / 16);
    for (float enough : {3.0f, 0.5f}) {
        places.clear();
        for (int cy = 0; cy < h; cy += cell)
            for (int cx = 0; cx < w; cx += cell) {
                int takenX = -100, takenY = -100;
                for (int pick = 0; pick < 2; pick++) {
                    float best = enough; int bx = -1, by = -1;
                    for (int y = cy; y < std::min(h, cy + cell); y++)
                        for (int x = cx; x < std::min(w, cx + cell); x++)
                            if (score_[y * w + x] > best && (std::abs(x - takenX) > 5 || std::abs(y - takenY) > 5)) {
                                best = score_[y * w + x]; bx = x; by = y;
                            }
                    if (bx < 0) break;
                    places.push_back((float)bx * 2); places.push_back((float)by * 2);
                    takenX = bx; takenY = by;
                }
            }
        if (places.size() >= 2 * 40) break;
    }
}

std::vector<Step> Tracker::next(const uint8_t* grey, int w, int h) {
    for (int l = 0; l < LEVELS; l++) std::swap(now_[l], before_[l]);
    now_[0].size(w, h);
    for (int y = 0; y < h; y++) std::memcpy(now_[0].row(y), grey + (size_t)y * w, w);
    now_[0].pad();
    for (int l = 1; l < LEVELS; l++) halve(now_[l - 1], now_[l]);
    std::vector<Step> steps;
    if (!started_) { started_ = true; return steps; }
    std::vector<float> places;
    corners(before_[1], places);
    auto all = [&](float dx, float dy) {
        std::vector<Step> found;
        for (size_t i = 0; i + 1 < places.size(); i += 2) {
            float x, y;
            if (follow(before_, now_, LEVELS, places[i], places[i + 1], dx, dy, x, y)) found.push_back({places[i], places[i + 1], x, y});
        }
        return found;
    };
    steps = all(0, 0);
    if (steps.size() < places.size() / 4) {                  // places holds two numbers per point: fewer than half found
        float dx = 0, dy = 0;
        jump(before_[LEVELS - 1], now_[LEVELS - 1], dx, dy);
        std::vector<Step> again = all(dx, dy);
        if (again.size() > steps.size()) steps.swap(again);
    }
    return steps;
}

// ================================================================ Study: how the camera moved

Study::Study(int width, int height) : long_(std::max(width, height)) {
    halfW_ = width / (2 * long_);
    halfH_ = height / (2 * long_);
}

void Study::add(const uint8_t* grey, int w, int h, double seconds) {
    const std::vector<Step> steps = tracker_.next(grey, w, h);
    time_.push_back(seconds);
    if (time_.size() > 1) first((int)time_.size() - 2, steps, 2 * halfW_ / w, 2 * halfH_ / h);
}

// The first idea of one turn, and which points move with the scene.
void Study::first(int, const std::vector<Step>& steps, double sx, double sy) {
    Pair pair;
    pair.first = (uint32_t)matches_.size();
    Vec turn;
    const int n = (int)steps.size();
    if (n >= 10) {
        std::vector<Spot> a(n), b(n);
        std::vector<double> dx(n), dy(n);
        for (int i = 0; i < n; i++) {
            a[i] = {((steps[i].x1 + 0.5) * sx - halfW_) / lens_, ((steps[i].y1 + 0.5) * sy - halfH_) / lens_};
            b[i] = {((steps[i].x2 + 0.5) * sx - halfW_) / lens_, ((steps[i].y2 + 0.5) * sy - halfH_) / lens_};
            dx[i] = b[i].x - a[i].x; dy[i] = b[i].y - a[i].y;
        }
        turn = {median(dy), -median(dx), 0};
        improve(a.data(), b.data(), n, lens_, 0.04, 3 * SHARP, 6, turn, pair.zoom);
        const Matrix m(back(turnOf(turn)));
        int near = 0;
        for (int i = 0; i < n; i++) {
            const Vec p = m * Vec{a[i].x, a[i].y, 1};
            const double ex = (b[i].x - (1 + pair.zoom) * p.x / p.z) * lens_, ey = (b[i].y - (1 + pair.zoom) * p.y / p.z) * lens_;
            if (ex * ex + ey * ey > 144 * SHARP * SHARP) continue;
            near++;
            matches_.push_back({(int16_t)std::lround(a[i].x * lens_ / UNIT), (int16_t)std::lround(a[i].y * lens_ / UNIT),
                                (int16_t)std::lround(b[i].x * lens_ / UNIT), (int16_t)std::lround(b[i].y * lens_ / UNIT)});
        }
        // Not strict yet: in a wild turn the picture itself bends, which only refine() understands.
        pair.ok = near >= 10 && near >= 0.3 * n && std::abs(pair.zoom) < 0.15;
        if (!pair.ok) matches_.resize(pair.first);
    }
    pair.count = (uint32_t)matches_.size() - pair.first;
    if (!pair.ok) { turn = {}; pair.zoom = 0; }
    pairs_.push_back(pair);
    turn_.push_back(turn);
}

// Pictures in which nothing could be followed (blur, darkness, a cut) take the turn of their neighbours.
void Study::fill() {
    const int n = (int)pairs_.size();
    for (int i = 0; i < n; i++) {
        if (pairs_[i].ok) continue;
        int p = i - 1, q = i + 1;
        while (p >= 0 && !pairs_[p].ok) p--;
        while (q < n && !pairs_[q].ok) q++;
        if (p < 0 || q >= n || q - p > 4) continue;
        const double s = (double)(i - p) / (q - p);
        turn_[i] = turn_[p] * (1 - s) + turn_[q] * s;
    }
}

// The turns again, now knowing that the rows of a picture are not filmed at the same time. In the end it can judge
// which turns are to be trusted.
double Study::refine(double lens, double readout, int from, int to, int rounds, int skip, bool judge, std::vector<Vec>& turn) {
    std::vector<Spot> a, b;
    double cost = 0;
    for (int round = 0; round < rounds; round++) {
        cost = 0;
        const std::vector<Bend> bends = bendsOf(turn, time_, from, to + 1);
        int counted = 0;
        for (int i = from; i <= to; i++) {
            Pair& pair = pairs_[i];
            if (!pair.ok) continue;
            a.clear(); b.clear();
            for (uint32_t k = 0; k < pair.count; k += skip) {
                const Match& m = matches_[pair.first + k];
                const double y1 = m.y1 * UNIT, y2 = m.y2 * UNIT;
                const Vec p = nudge(bends[i - from].at(readout * y1 / (2 * halfH_)), {m.x1 * UNIT / lens, y1 / lens, 1});
                const Vec q = nudge(bends[i - from + 1].at(readout * y2 / (2 * halfH_)), {m.x2 * UNIT / lens, y2 / lens, 1});
                a.push_back({p.x / p.z, p.y / p.z}); b.push_back({q.x / q.z, q.y / q.z});
            }
            double zoom = pair.zoom;
            cost += improve(a.data(), b.data(), (int)a.size(), lens, round < 2 ? 4 * SHARP : SHARP, SHARP, 4, turn[i], zoom);
            counted++;
            if (!judge || round + 1 < rounds) continue;
            const Matrix m(back(turnOf(turn[i])));
            int good = 0;
            for (size_t k = 0; k < a.size(); k++) {
                const Vec t = m * Vec{a[k].x, a[k].y, 1};
                const double ex = b[k].x - (1 + zoom) * t.x / t.z, ey = b[k].y - (1 + zoom) * t.y / t.z;
                good += ex * ex + ey * ey < 9 * SHARP * SHARP / (lens * lens);
            }
            if (good < 10 || good < 0.2 * a.size()) pair.ok = false;
        }
        if (counted) cost /= counted;
    }
    return cost;
}

// Lens and reading time are not written in the film. Those that explain the points best are the right ones.
void Study::calibrate() {
    const int n = (int)turn_.size();
    std::vector<double> gaps;
    for (int i = 0; i < n; i++) gaps.push_back(time_[i + 1] - time_[i]);
    gap_ = std::max(1e-3, median(gaps));
    // The wildest 300 pictures say the most.
    const int length = std::min(n, 300);
    std::vector<double> wild(n + 1, 0);
    for (int i = 0; i < n; i++) {
        const Vec d = i ? turn_[i] - turn_[i - 1] : Vec{};
        wild[i + 1] = wild[i] + std::sqrt(dot(d, d));
    }
    int from = 0;
    for (int i = 0; i + length <= n; i++) if (wild[i + length] - wild[i] > wild[from + length] - wild[from]) from = i;
    const int to = from + length - 1;

    auto cost = [&](double lens, double readout) {
        std::vector<Vec> turn = turn_;
        if (lens != 0.8) for (int i = std::max(0, from - 1); i <= std::min(n - 1, to + 1); i++) { turn[i].x *= 0.8 / lens; turn[i].y *= 0.8 / lens; }
        return refine(lens, readout, from, to, 4, 2, false, turn);
    };
    auto closer = [&](double lens, double& best, double& value, double step, double until) {
        for (; step > until; step /= 2)
            for (double r : {best - step, best + step}) {
                if (std::abs(r) > 1.05 * gap_) continue;
                const double c = cost(lens, r);
                if (c < value) { value = c; best = r; }
            }
    };
    const double still = cost(0.8, 0);
    double best = 0, value = still;
    for (int k = -5; k <= 5; k++) {
        if (!k) continue;
        const double c = cost(0.8, k * 0.2 * gap_);
        if (c < value) { value = c; best = k * 0.2 * gap_; }
    }
    closer(0.8, best, value, 0.1 * gap_, 0.02 * gap_);
    if (value > 0.985 * still) { best = 0; value = still; }
    double lens = 0.8, lensValue = value;
    for (double f : {0.45, 0.55, 0.67, 0.95, 1.15, 1.4, 1.8, 2.5}) {
        const double c = cost(f, best);
        if (c < lensValue) { lensValue = c; lens = f; }
    }
    if (lensValue > 0.985 * value) lens = 0.8;
    else if (best != 0) closer(lens, best, lensValue, 0.1 * gap_, 0.02 * gap_);
    if (lens != lens_) for (Vec& t : turn_) { t.x *= lens_ / lens; t.y *= lens_ / lens; }
    lens_ = lens;
    readout_ = best;
}

void Study::finish() {
    if (turn_.empty()) return;
    fill();
    calibrate();
    refine(lens_, readout_, 0, (int)turn_.size() - 1, 6, 1, true, turn_);
    fill();
    curve_.clear();
    for (const Bend& b : bendsOf(turn_, time_, 0, frames() - 1)) curve_.insert(curve_.end(), {b.b, b.c, b.later, b.sooner});
    way_.assign(1, Turn{});
    for (const Vec& t : turn_) {
        Turn q = way_.back() * turnOf(t);
        const double k = 1 / std::sqrt(q.w * q.w + q.x * q.x + q.y * q.y + q.z * q.z);
        way_.push_back({q.w * k, q.x * k, q.y * k, q.z * k});
    }
}

// ================================================================ Study: the calm path

struct Study::Eye {
    Matrix fix;
    Bend bend;
    double trust;
};

Study::Eye Study::eye(int i, double trust) const {
    const Vec* c = &curve_[4 * (size_t)i];
    return {Matrix(turnOf(shift_[i] * trust)), {c[0], c[1], c[2], c[3]}, wish_.wobble ? trust : 0};
}

Turn Study::camera(int i) const { return way_[i] * turnOf(shift_[i] * trust_[i]); }

// Where the spot (x, y) of the new picture is in the filmed one.
void Study::source(const Eye& eye, double x, double y, double crop, double& sx, double& sy) const {
    const double k = (1 - crop) / lens_;
    const Vec ray = eye.fix * Vec{x * k, y * k, 1};
    sx = ray.x / ray.z * lens_; sy = ray.y / ray.z * lens_;
    for (int round = 0; round < 3; round++) {                // the row decides the time, and the time the row
        const Vec p = nudge(eye.bend.at(readout_ * sy / (2 * halfH_)) * -eye.trust, ray);
        sx = p.x / p.z * lens_; sy = p.y / p.z * lens_;
    }
}

// How far from the middle the edge of the new picture gets.
void Study::reach(const Eye& eye, double crop, double& x, double& y) const {
    x = y = 0;
    for (int k = 0; k <= 4; k++) {
        const double s = k * 0.5 - 1;
        const double spots[4][2] = {{s, -1}, {s, 1}, {-1, s}, {1, s}};
        for (const auto& p : spots) {
            double sx, sy;
            source(eye, p[0] * halfW_, p[1] * halfH_, crop, sx, sy);
            x = std::max(x, std::abs(sx)); y = std::max(y, std::abs(sy));
        }
    }
}

bool Study::fits(int i, double crop, double trust) const {
    double x, y;
    reach(eye(i, trust), view(crop), x, y);
    const double room = wish_.fill ? 1 + crop : 1;           // what is further out than this would have to be made up
    return x <= halfW_ * room && y <= halfH_ * room;
}

std::vector<Vec> Study::calm() const {
    std::vector<Vec> out(turn_.size());
    for (size_t i = 0; i < out.size(); i++)
        out[i] = vecOf(back(turnOf(shift_[i] * trust_[i])) * turnOf(turn_[i]) * turnOf(shift_[i + 1] * trust_[i + 1]));
    return out;
}

// Finds the corrections c that make path + c as calm as possible: little speed and little change of speed,
// like a camera on rails, while the picture stays inside its margins. Solved by ADMM: one step makes the
// path calm, the next pulls it back inside, until both agree.
void Study::smooth(std::vector<Vec> path, const std::vector<double>& mx, const std::vector<double>& my,
                   std::vector<Vec>& c) const {
    const int n = (int)path.size();
    // Tilting moves the picture less than turning does, so it counts for less. The room goes to what the eye sees most.
    const double tilt = 0.5;
    for (int i = 0; i < n; i++) { path[i].z *= tilt; c[i].z *= tilt; }
    std::vector<double> h(n - 1);
    for (int i = 0; i + 1 < n; i++) h[i] = std::min(4.0, std::max(0.25, (time_[i + 1] - time_[i]) / gap_));
    // The matrix of the calm: three diagonals of a symmetric one.
    std::vector<double> q0(n, 0), q1(n, 0), q2(n, 0);
    for (int i = 0; i + 1 < n && !wish_.follow; i++) { const double w = 1 / h[i]; q0[i] += w; q0[i + 1] += w; q1[i] -= w; }
    const double rounding = 0.45 / gap_, bend = wish_.follow ? 1 : rounding * rounding;
    for (int i = 1; i + 1 < n; i++) {
        const double p = 1 / h[i - 1], q = 1 / h[i], w = bend * 2 / (h[i - 1] + h[i]);
        q0[i - 1] += w * p * p; q0[i] += w * (p + q) * (p + q); q0[i + 1] += w * q * q;
        q1[i - 1] -= w * p * (p + q); q1[i] -= w * q * (p + q); q2[i - 1] += w * p * q;
    }
    // The pull back to the filmed path. Very soft, or so that everything slower than 0.6 times a second stays.
    const double home = wish_.follow ? std::pow(2 * 3.14159265 * 0.6 * gap_, 4) : (gap_ / 10) * (gap_ / 10);
    std::vector<Vec> pull(n);
    for (int i = 0; i < n; i++) {
        Vec v = path[i] * q0[i];
        if (i > 0) v = v + path[i - 1] * q1[i - 1];
        if (i > 1) v = v + path[i - 2] * q2[i - 2];
        if (i + 1 < n) v = v + path[i + 1] * q1[i];
        if (i + 2 < n) v = v + path[i + 2] * q2[i];
        pull[i] = v;
    }
    std::vector<double> d(n), l1(n, 0), l2(n, 0);
    double rho = wish_.follow ? 10 * home : 0.02;
    auto factor = [&] {
        for (int i = 0; i < n; i++) {
            l2[i] = i > 1 ? q2[i - 2] / d[i - 2] : 0;
            l1[i] = i > 0 ? (q1[i - 1] - (i > 1 ? l2[i] * d[i - 2] * l1[i - 1] : 0)) / d[i - 1] : 0;
            d[i] = q0[i] + home + rho - (i > 0 ? l1[i] * l1[i] * d[i - 1] : 0) - (i > 1 ? l2[i] * l2[i] * d[i - 2] : 0);
        }
    };
    factor();
    // How far the corners of the picture go for a correction: u for left and right, v for up and down.
    const double out = 1 - view(wish_.crop), X = halfW_ * out / lens_, Y = halfH_ * out / lens_;
    const Vec u = Vec{X * Y, 1 + X * X, Y / tilt} * lens_, v = Vec{1 + Y * Y, X * Y, X / tilt} * lens_;
    const double uu = dot(u, u), vv = dot(v, v);
    auto keep = [&](Vec p, int i) {                          // the nearest correction that stays inside
        const Vec a{std::abs(p.x), std::abs(p.y), std::abs(p.z)};
        if (dot(u, a) <= mx[i] && dot(v, a) <= my[i]) return p;
        double s = 0, t = 0;
        Vec x = a;
        auto cut = [&] { x = a - u * s - v * t; x = {std::max(0.0, x.x), std::max(0.0, x.y), std::max(0.0, x.z)}; };
        for (int round = 0; round < 12; round++) {
            s = std::max(0.0, s + (dot(u, x) - mx[i]) / uu); cut();
            t = std::max(0.0, t + (dot(v, x) - my[i]) / vv); cut();
        }
        x = x * std::min(1.0, std::min(mx[i] / std::max(1e-12, dot(u, x)), my[i] / std::max(1e-12, dot(v, x))));
        return Vec{std::copysign(x.x, p.x), std::copysign(x.y, p.y), std::copysign(x.z, p.z)};
    };
    std::vector<Vec> z(n), y(n), r(n);
    for (int i = 0; i < n; i++) z[i] = keep(c[i], i);
    for (int round = 1; round <= 600; round++) {
        for (int i = 0; i < n; i++) {
            r[i] = (z[i] - y[i]) * rho - pull[i];
            if (i > 0) r[i] = r[i] - r[i - 1] * l1[i];
            if (i > 1) r[i] = r[i] - r[i - 2] * l2[i];
        }
        for (int i = n - 1; i >= 0; i--) {
            c[i] = r[i] * (1 / d[i]);
            if (i + 1 < n) c[i] = c[i] - c[i + 1] * l1[i + 1];
            if (i + 2 < n) c[i] = c[i] - c[i + 2] * l2[i + 2];
        }
        double apart = 0, moved = 0, size = 0, force = 0;
        for (int i = 0; i < n; i++) {
            const Vec mixed = c[i] * 1.6 - z[i] * 0.6, before = z[i];
            z[i] = keep(mixed + y[i], i);
            y[i] = y[i] + mixed - z[i];
            const Vec e = c[i] - z[i], m = z[i] - before;
            apart += dot(e, e); moved += dot(m, m); size += dot(z[i], z[i]); force += dot(y[i], y[i]);
        }
        if (apart < 1e-7 * size && moved < 1e-7 * size) break;
        if (round % 20 == 0 && round <= 400 && size > 0 && force > 0) {
            const double ratio = std::sqrt((apart / size) / std::max(1e-30, moved / force));
            if (ratio > 2 || ratio < 0.5) {
                const double change = std::min(5.0, std::max(0.2, ratio));
                rho *= change;
                for (Vec& f : y) f = f * (1 / change);
                factor();
            }
        }
    }
    for (Vec& v : c) v.z /= tilt;
}

Result Study::plan(const Wish& wish) {
    wish_ = wish;
    const int n = frames();
    const double crop = wish.crop;
    shift_.assign(n, {});
    trust_.assign(n, 1);
    crop_ = crop;
    Result result;
    if (n >= 5) {
        const double roomX = crop * halfW_, roomY = crop * halfH_;
        std::vector<double> mx(n, 0.97 * roomX), my(n, 0.97 * roomY);
        const double outW = halfW_ * (1 - view(crop)), outH = halfH_ * (1 - view(crop)), X = outW / lens_, Y = outH / lens_;
        const Vec u = Vec{X * Y, 1 + X * X, Y} * lens_, v = Vec{1 + Y * Y, X * Y, X} * lens_;
        std::vector<Vec> path(n);
        for (int round = 0; round < 4 && wish.shake; round++) {
            const std::vector<Vec> left = calm();
            Vec sum;
            for (int i = 0; i < n; i++) { path[i] = sum - shift_[i]; if (i + 1 < n) sum = sum + left[i]; }
            smooth(path, mx, my, shift_);
            for (int i = 0; i < n; i++) {                    // the sums above are straight lines, the truth is not quite
                double x, y;
                reach(eye(i, 1), view(crop), x, y);
                const Vec a{std::abs(shift_[i].x), std::abs(shift_[i].y), std::abs(shift_[i].z)};
                mx[i] = std::max(0.05 * roomX, 0.97 * roomX - std::max(0.0, x - outW - dot(u, a)));
                my[i] = std::max(0.05 * roomY, 0.97 * roomY - std::max(0.0, y - outH - dot(v, a)));
            }
        }
        auto all = [&](double k) { for (int i = 0; i < n; i++) if (!fits(i, k, 1)) return false; return true; };
        if (all(crop)) {                                     // no more border than needed
            double low = 0, high = crop;
            for (int k = 0; k < 7; k++) { const double mid = (low + high) / 2; (all(mid) ? high : low) = mid; }
            crop_ = high;
        } else {                                             // a few pictures jump too far: correct them a little less
            std::vector<float> need(n, 1), least(n, 1);
            auto most = [&](int i) {
                double low = 0, high = 1;
                for (int k = 0; k < 10; k++) { const double mid = (low + high) / 2; (fits(i, crop, mid) ? low : high) = mid; }
                return (float)low;
            };
            for (int i = 0; i < n; i++) if (!fits(i, crop, 1)) need[i] = most(i);
            const int reachOut = 6;
            for (int i = 0; i < n; i++)
                for (int k = std::max(0, i - reachOut); k <= std::min(n - 1, i + reachOut); k++) least[i] = std::min(least[i], need[k]);
            for (int i = 0; i < n; i++) {
                float sum = 0;
                for (int k = -reachOut; k <= reachOut; k++) sum += least[std::max(0, std::min(n - 1, i + k))];
                trust_[i] = sum / (2 * reachOut + 1);
                if (!fits(i, crop, trust_[i])) trust_[i] = most(i);
            }
        }
        const std::vector<Vec> left = calm();
        auto jolt = [&](const std::vector<Vec>& t) {
            double sum = 0;
            for (int i = 1; i + 1 < n; i++) { const Vec e = t[i] - t[i - 1]; sum += dot(e, e); }
            return std::sqrt(sum / (n - 2)) * lens_ * long_;
        };
        result.shakeBefore = jolt(turn_);
        result.shakeAfter = jolt(left);
    }
    int ok = 0;
    for (const Pair& p : pairs_) ok += p.ok;
    result.followed = pairs_.empty() ? 0 : (double)ok / pairs_.size();
    result.crop = crop_; result.readout = readout_; result.lens = lens_;
    return result;
}

int Study::opening() const {
    int i = 1;
    for (; i < frames() && time_[i] - time_[0] < 1.5; i++) {
        const Vec d = vecOf(back(camera(0)) * way_[i]);
        if (dot(d, d) > 0.16) break;
    }
    return std::min(i, frames());
}

void Study::past(int i, int columns, int rows, float* out) const {
    i = std::max(0, std::min(frames() - 1, i));
    const Matrix m(i ? back(camera(i - 1)) * camera(i) : Turn{});
    const double k = (1 - view(crop_)) / lens_;
    for (int r = 0; r <= rows; r++)
        for (int c = 0; c <= columns; c++) {
            const Vec p = m * Vec{(2.0 * c / columns - 1) * halfW_ * k, (2.0 * r / rows - 1) * halfH_ * k, 1};
            *out++ = (float)(p.x / p.z / k / (2 * halfW_) + 0.5);
            *out++ = (float)(p.y / p.z / k / (2 * halfH_) + 0.5);
        }
}

void Study::mesh(int i, int seen, int columns, int rows, float* out) const {
    i = std::max(0, std::min(frames() - 1, i));
    seen = std::max(0, std::min(frames() - 1, seen));
    Eye e = eye(i, trust_[i]);
    if (seen != i) e.fix = Matrix(back(way_[i]) * camera(seen));
    for (int r = 0; r <= rows; r++)
        for (int c = 0; c <= columns; c++) {
            double x, y;
            source(e, (2.0 * c / columns - 1) * halfW_, (2.0 * r / rows - 1) * halfH_, view(crop_), x, y);
            *out++ = (float)(x / (2 * halfW_) + 0.5);
            *out++ = (float)(y / (2 * halfH_) + 0.5);
        }
}

}  // namespace steady
