// bench film.grey w h W H crop times.txt out.mesh out.csv [fill] [only-shake|only-wobble] [follow] : the app's core without a phone. Prints what it found.
#include "../app/src/main/cpp/steady.h"
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <string>

int main(int count, char** a) {
    const int w = atoi(a[2]), h = atoi(a[3]);
    steady::Study study(atoi(a[4]), atoi(a[5]));
    FILE *film = fopen(a[1], "rb"), *times = fopen(a[7], "r"), *out = fopen(a[8], "wb");
    std::vector<uint8_t> grey((size_t)w * h);
    double t;
    auto now = [] { return std::chrono::duration<double>(std::chrono::steady_clock::now().time_since_epoch()).count(); };
    const double t0 = now();
    while (fread(grey.data(), 1, grey.size(), film) == grey.size() && fscanf(times, "%lf", &t) == 1) study.add(grey.data(), w, h, t);
    const double t1 = now();
    study.finish();
    const double t2 = now();
    steady::Wish wish;
    wish.crop = atof(a[6]);
    for (int i = 10; i < count; i++) {
        const std::string s = a[i];
        if (s == "fill") wish.fill = true;
        if (s == "only-shake") wish.wobble = false;
        if (s == "only-wobble") wish.shake = false;
        if (s == "follow") wish.follow = true;
    }
    const steady::Result r = study.plan(wish);
    const double t3 = now();
    printf("{\"frames\":%d,\"crop\":%.4f,\"before\":%.3f,\"after\":%.3f,\"readout\":%.5f,\"lens\":%.3f,\"followed\":%.3f,"
           "\"msTrack\":%.2f,\"sFinish\":%.2f,\"sPlan\":%.2f,\"turns\":[",
           study.frames(), r.crop, r.shakeBefore, r.shakeAfter, r.readout, r.lens, r.followed,
           1000 * (t1 - t0) / study.frames(), t2 - t1, t3 - t2);
    const auto& turns = study.turns();
    for (size_t i = 0; i < turns.size(); i++) printf("%s[%.7f,%.7f,%.7f]", i ? "," : "", turns[i].x, turns[i].y, turns[i].z);
    printf("]}\n");
    if (FILE* csv = a[9] ? fopen(a[9], "w") : nullptr) {
        for (int i = 0; i < study.frames(); i++) {
            const steady::Vec c = study.shift(i), t = i < (int)turns.size() ? turns[i] : steady::Vec{};
            fprintf(csv, "%d,%.5f,%.5f,%.5f,%.5f,%.5f,%.5f,%.3f,%d\n", i, t.x, t.y, t.z, c.x, c.y, c.z, study.trust(i), i < (int)turns.size() && study.found(i));
        }
        fclose(csv);
    }
    std::vector<float> mesh(33 * 33 * 2);
    for (int i = 0; i < study.frames(); i++) { study.mesh(i, i, 32, 32, mesh.data()); fwrite(mesh.data(), 4, mesh.size(), out); }
    return 0;
}
