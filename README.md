# PoseCraft
Changing Minecraft user interaction forever...
A client-side Fabric mod for Minecraft 26.3 that turns your webcam into body language: your arms, head and torso drive your player model in real time.

Status: early development (v0.1). Multiplayer poses work through the PoseCraft relay (demo).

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
| G | Perform: hold (or tap, in settings) to show your pose |

Settings: type `/posecraft`, use the Mod Menu "Config" button, or bind "Open PoseCraft Settings".

## Multiplayer

Other PoseCraft players near you see your poses on **any server**, with nothing installed on the server. Poses travel through the PoseCraft relay, a small standalone program (`relay/`). Only joint angles are sent (about 27 bytes, 20 times a second), never camera images. The relay checks each player's Minecraft account with Mojang, and only passes poses between players who can see each other.

PoseCraft is in demo: the default relay runs on the developer's PC, so it isn't always online. When it's offline, the mod says so in chat and everything else keeps working.

### Hosting a relay

```
./gradlew :relay:jar
```

Copy `relay/build/libs/posecraft-relay.jar` and `relay/start-relay.bat` to the host machine (Java 21+) and run the .bat. It listens on port 25580. To let others reach it without sharing your home IP, use a tunnel such as [playit.gg](https://playit.gg). Players enter the address under Settings → Multiplayer → Relay Address.

### Testing on one machine

Run the relay with `--offline` (skips account checks, for dev accounts only), then `./gradlew runClient` and `./gradlew runClient2` (a second window named "Friend"). Open a world to LAN in one and join it from the other.

## Building

Requires JDK 25.

```
./gradlew build
./gradlew runClient
```

## Third-party models

`src/client/resources/assets/posecraft/models/` contains MediaPipe BlazePose models (`pose_detection.onnx`, `pose_landmarks_detector_full.onnx`, `anchors.csv`) from Google's MediaPipe, converted to ONNX by Unity. They are licensed under the Apache License 2.0.
