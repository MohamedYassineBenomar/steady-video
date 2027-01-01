// Steady Video: finds out how the camera moved from the pictures alone, and plans a calmer path.
//
// 1. Tracker   follows a few hundred points from each picture to the next.
// 2. Study     turns them into the camera's rotation, like a gyroscope would have measured it,
//              together with the lens and the time the sensor needs to read a picture from top to bottom.
// 3. plan()    looks for the calmest path whose picture still fits inside the filmed one.
// 4. mesh()    says for every spot of a new picture where to take it from, row by row in time.
//
// Places in a picture are measured from its middle, in units of its longer side.
#pragma once
#include <cstdint>
#include <vector>

namespace steady {

struct Vec { double x = 0, y = 0, z = 0; };
struct Turn { double w = 1, x = 0, y = 0, z = 0; };          // a rotation, as a unit quaternion
struct Match { int16_t x1, y1, x2, y2; };                    // one point in two pictures, 1/50000 units

struct Grey {
    static constexpr int PAD = 16;                           // the edge is repeated this far outwards
    int w = 0, h = 0, stride = 0;
    std::vector<uint8_t> data;
    void size(int width, int height);
    void pad();
    uint8_t* row(int y) { return data.data() + (size_t)(y + PAD) * stride + PAD; }
    const uint8_t* row(int y) const { return data.data() + (size_t)(y + PAD) * stride + PAD; }
};

struct Step { float x1, y1, x2, y2; };                       // a point followed, in pixels

class Tracker {
public:
    std::vector<Step> next(const uint8_t* grey, int w, int h);
private:
    static constexpr int LEVELS = 4;
    Grey now_[LEVELS], before_[LEVELS];
    bool started_ = false;
    std::vector<float> xx_, xy_, yy_, score_;
    void corners(const Grey& g, std::vector<float>& places);
};

// What the user wants.
struct Wish {
    double crop = 0.14;                                      // share of width and height that may go, or be filled in
    bool fill = false;                                       // nothing is cut: the picture keeps its size, its edges get filled
    bool shake = true;                                       // calm the camera's path
    bool wobble = true;                                      // straighten what bends because the rows are not filmed at once
    bool follow = false;                                     // stay close to the filmed path, only take out the trembling
};

struct Result { double crop = 0, shakeBefore = 0, shakeAfter = 0, readout = 0, lens = 0, followed = 0; };

class Study {
public:
    Study(int width, int height);
    void add(const uint8_t* grey, int w, int h, double seconds);
    void finish();
    Result plan(const Wish& wish);
    // For (columns+1)*(rows+1) spots of a new picture, where to take them from: pairs, 0..1 from the top left.
    void mesh(int frame, int camera, int columns, int rows, float* out) const;  // from a filmed picture, as new picture `camera` sees it
    void past(int camera, int columns, int rows, float* out) const;             // from the new picture before this one
    int opening() const;                                     // how many pictures can help to fill the edges of the first
    int frames() const { return (int)time_.size(); }
    const std::vector<Vec>& turns() const { return turn_; }
    bool found(int i) const { return pairs_[i].ok; }
    Vec shift(int i) const { return shift_[i]; }
    double trust(int i) const { return trust_[i]; }

private:
    struct Pair { uint32_t first = 0, count = 0; double zoom = 0; bool ok = false; };
    Tracker tracker_;
    double halfW_, halfH_;
    double lens_ = 0.8, readout_ = 0, gap_ = 1 / 30.0;
    std::vector<double> time_;
    std::vector<Match> matches_;
    std::vector<Pair> pairs_;                                // pair i is picture i to i+1
    std::vector<Vec> turn_;                                  // how the camera turned in between
    std::vector<Vec> curve_;                                 // four per picture: how it goes on within a picture
    std::vector<Vec> shift_;                                 // the planned correction of every picture
    std::vector<float> trust_;                               // 1: the whole correction, less where it would not fit
    std::vector<Turn> way_;                                  // where the camera pointed
    double crop_ = 0;
    Wish wish_;

    struct Eye;                                              // what source() needs to know about one picture
    double long_;                                            // the longer side in pixels
    void first(int i, const std::vector<Step>& steps, double sx, double sy);
    void fill();
    double refine(double lens, double readout, int from, int to, int rounds, int skip, bool judge, std::vector<Vec>& turn);
    void calibrate();
    Eye eye(int frame, double trust) const;
    Turn camera(int i) const;                                // where the new camera points
    double view(double crop) const { return wish_.fill ? 0 : crop; }
    void source(const Eye& eye, double x, double y, double crop, double& sx, double& sy) const;
    void reach(const Eye& eye, double crop, double& x, double& y) const;
    bool fits(int frame, double crop, double trust) const;
    std::vector<Vec> calm() const;                           // the turns that are left after the correction
    void smooth(std::vector<Vec> path, const std::vector<double>& mx, const std::vector<double>& my,
                std::vector<Vec>& c) const;
};

}  // namespace steady
