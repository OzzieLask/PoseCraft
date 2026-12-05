# PoseCraft
Changing Minecraft user interaction forever...
A client-side Fabric mod for Minecraft 26.3 that turns your webcam into body language: your arms, head and torso drive your player model in real time.

Status: early development (v0.1). Client-only for now; other players don't see your pose yet. <-- GOAL

## How it works

- **Capture:** the webcam is read through SDL3's camera API, which ships with Minecraft. (To help me establish Contact Snaps and debug)
- **Tracking:** MediaPipe BlazePose (detector + full landmark model) runs inside the mod with ONNX Runtime.
- **Solving:** landmarks become joint angles. Depth is rebuilt from bone lengths measured in a T-pose calibration, wrists take over when elbows are foreshortened, and hands snap onto the blocky body when they touch it.
- **Animation:** [Player Animation Library](https://modrinth.com/mod/player-animation-library) poses the model, and [Bendable Cuboids](https://modrinth.com/mod/bendable-cuboids) bends the elbows and knees.

## Keys (rebindable)

| Key | Action |
|-----|--------|
| M | Toggle mocap |
| N | Toggle camera preview |
| K | Recalibrate (T-pose) |
| J | Record a tracking clip for debugging (saved to `posecraft-recordings/`) |

## Building

Requires JDK 25.

```
./gradlew build
./gradlew runClient
```

## Third-party models

`src/client/resources/assets/posecraft/models/` contains MediaPipe BlazePose models (`pose_detection.onnx`, `pose_landmarks_detector_full.onnx`, `anchors.csv`) from Google's MediaPipe, converted to ONNX by Unity. They are licensed under the Apache License 2.0.
