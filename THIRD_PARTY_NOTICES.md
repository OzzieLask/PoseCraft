# Third-party notices

The PoseCraft mod jar bundles the following third-party software. Each is under
its own license, not PoseCraft's.

## MediaPipe BlazePose models

Files: `assets/posecraft/models/pose_detection.onnx`,
`assets/posecraft/models/pose_landmarks_detector_full.onnx`,
`assets/posecraft/models/anchors.csv`

From Google's MediaPipe (https://github.com/google-ai-edge/mediapipe), converted
to ONNX by Unity. Licensed under the Apache License, Version 2.0. The full
license text is in `licenses/LICENSE-Apache-2.0.txt`.

## MediaPipe Hands model

File: `assets/posecraft/models/hand_landmarks_detector.onnx`

From Google's MediaPipe, converted to ONNX by the OpenCV Zoo
(https://github.com/opencv/opencv_zoo, `handpose_estimation_mediapipe`).
Licensed under the Apache License, Version 2.0
(`licenses/LICENSE-Apache-2.0.txt`).

## ONNX Runtime

Microsoft ONNX Runtime (https://github.com/microsoft/onnxruntime). Licensed
under the MIT License (`licenses/LICENSE-onnxruntime-MIT.txt`). Its own
third-party notices ship inside the bundled ONNX Runtime jar, which is repacked to
contain only the Windows x64 native libraries.

## Player Animation Library and Bendable Cuboids

Bundled Fabric mods (https://modrinth.com/mod/player-animation-library,
https://modrinth.com/mod/bendable-cuboids). Each ships inside the PoseCraft jar
unchanged, with its own license.
