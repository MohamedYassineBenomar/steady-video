# Steady Video

Android app that makes a shaky video calm. Choose a video (or share one from the gallery), press **Make it steady**, and the new video is saved in the album "Steady Video". Everything happens on the phone, without internet. Android 10 or newer.

Download: [Steady-Video.apk](https://github.com/MohamedYassineBenomar/steady-video/releases/latest/download/Steady-Video.apk)

## Compare
**Compare side by side** fills the screen: the video as it was on the left, the steady one on the right, always at the same moment. Or **One picture** with a line to drag: left of it before, right of it after. Play at full, half or quarter speed, pause, or go to any moment. The message "Your steady video is ready" opens it at once, also when the phone has stopped the app in the meantime.

## How it works
1. **Reading the movement.** About 250 points are followed from every picture to the next. Together they give the camera's rotation, as a gyroscope would have measured it, also when people or cars move through the picture. The lens, and the time the sensor needs to read a picture from top to bottom, are found from the film itself.
2. **Planning.** The app looks for the calmest camera path that still fits inside the filmed picture: standing still where possible, gliding where not. The strength decides how much border may go: up to 4, 7 or 11 % on each edge, and never more than needed. No black borders.
3. **Building.** Every picture is drawn anew as the calm camera would have seen it, row by row in time, which also takes out the wobble ("jelly") of phone cameras. Size, frame rate and direction stay the same, and the sound is copied as it is.

## Advanced options
- **Edges: don't cut.** The picture keeps its size. Where the calm picture reaches beyond the filmed one, its edges are filled from other moments of the film: every new picture is laid over the one before it, moved to where the camera now points. The edges of the first picture come from the second and a half that follows. What nobody has filmed is a soft mirror image. Things that move across the edge can look smeared.
- **How much** may be cut or filled in, from 1 to 15 % at each edge.
- **Correct** both, only the shaking, or only the wobble.
- **Camera movement:** the calmest path, or close to your own movements with only the trembling taken out.
- **Sharper picture** and **best quality** (1.8 times the data).

What it cannot do: take out the blur that fast shaking leaves inside a picture, or follow a film that is almost black.

## The code
- `app/src/main/cpp/steady.cpp`: steps 1 and 2 and the map for step 3. Plain C++, no libraries.
- `Film.kt` reads films, `Gl.kt` draws, `Make.kt` does both halves of the work and writes the new film, `Work.kt` keeps it going in the background, `MainActivity.kt` is the screen.
- `tools/bench.py` tests the core on a computer: films with a known camera path, and real shaky films next to FFmpeg's stabilizer. `tools/measure.py` measures shaking with OpenCV, not with the app's own code.
- `tools/e2e.py` uses the app on an emulator like a person and measures the films it makes.

## Release
Raise `appVersionName` in `gradle.properties`, push to `main`, wait for a green Build, then `tools/publish.sh <run id>`. The signing key is not in this repository.
