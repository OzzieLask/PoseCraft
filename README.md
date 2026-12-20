# PoseCraft
Changing Minecraft user interaction forever...
A client-side Fabric mod for Minecraft 26.3 that turns your webcam into body language: your arms, head and torso drive your player model in real time.

Status: early development (v0.2). Multiplayer poses work through the PoseCraft relay (demo). *This is a clone of an older repository

## Install

You need Minecraft Java Edition **26.3**, a webcam, and **64-bit Windows** (mocap doesn't run on Mac or Linux yet).

1. Install **Fabric Loader** (0.20.1 or newer) for Minecraft 26.3 with the installer from [fabricmc.net/use](https://fabricmc.net/use/installer/).
2. Download **Fabric API** for 26.3 from [Modrinth](https://modrinth.com/mod/fabric-api).
3. Download the PoseCraft `.jar` from the [latest release](https://github.com/OzzieLask/PoseCraft/releases/latest). If you had an older PoseCraft jar, delete it from your `mods` folder.
4. Put both jars in your `.minecraft\mods` folder. On Windows, press Win+R, type `%appdata%\.minecraft\mods` and press Enter. Create the `mods` folder if it doesn't exist.
5. Start the **Fabric 26.3** profile in the Minecraft Launcher.
6. In a world, press **M** to start mocap. Step back so the camera sees you from the waist up and follow the on-screen T-pose calibration. Press **K** any time to recalibrate.

Player Animation Library and Bendable Cuboids are bundled inside PoseCraft; you don't need to install them. [Mod Menu](https://modrinth.com/mod/modmenu) is optional and adds a Config button.

Close other apps that use the webcam (Zoom, Discord, OBS) first: only one app can use it at a time.

## How it works

- **Capture:** the webcam is read through SDL3's camera API, which ships with Minecraft. (To help me establish Contact Snaps and debug)
- **Tracking:** MediaPipe BlazePose (detector + full landmark model) and the MediaPipe hand landmark model run inside the mod with ONNX Runtime.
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

Other PoseCraft players near you see your poses on **any server**, with nothing installed on the server. Poses travel through the PoseCraft relay, a small standalone program (`relay/`). Only joint angles are sent (under 70 bytes, 20 times a second), never camera images. The relay checks each player's Minecraft account with Mojang, and only passes poses between players who can see each other.

PoseCraft is in demo: the default relay runs on the developer's PC, so it isn't always online. When it's offline, the mod says so in chat and everything else keeps working.

### Hosting a relay

```
./gradlew :relay:relayZip
```

Unzip `relay/build/posecraft-relay.zip` on the host machine (Java 21+) and run `start-relay.bat`. It listens on port 25580, for programs on that machine only. To let others reach it without sharing your home IP, add a free "Minecraft Java" tunnel in [playit.gg](https://playit.gg) to `127.0.0.1:25580`: relay connections open like a Minecraft client joining a server, so Minecraft tunnels carry them. Players enter the address (like a server address) under Settings → Multiplayer → Relay Address.

### Testing on one machine

Run the relay with `--offline` (`java -jar relay/build/libs/posecraft-relay.jar --offline`) (skips account checks, for dev accounts only), then `./gradlew runClient` and `./gradlew runClient2` (a second window named "Friend"). Set Relay Address to `localhost:25580` in both, open a world to LAN in one and join it from the other.

## Building

Requires JDK 25.

```
./gradlew build
./gradlew runClient
```

## Third-party models

`src/client/resources/assets/posecraft/models/` contains MediaPipe BlazePose models (`pose_detection.onnx`, `pose_landmarks_detector_full.onnx`, `anchors.csv`) from Google's MediaPipe, converted to ONNX by Unity, and the MediaPipe hand model (`hand_landmarks_detector.onnx`), converted by the OpenCV Zoo. They are licensed under the Apache License 2.0.
