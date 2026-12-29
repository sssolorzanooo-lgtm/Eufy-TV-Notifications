# Third-party software

The app's APK includes the following software. Each keeps its own licence.

| Component | Used for | Licence |
|---|---|---|
| [eufy-security-client](https://github.com/bropat/eufy-security-client) and its npm dependencies | Talking to Eufy and the HomeBase (default backend) | MIT (dependencies: see their licence notes, kept next to the bundled bridge as `main.js.LEGAL.txt`) |
| [@mega-yfue/eufy-sdk](https://www.npmjs.com/package/@mega-yfue/eufy-sdk) and its npm dependencies | Experimental Eufy Mega device support (64-bit Node 24+ only, opt-in) | Apache-2.0 (dependencies: see their licence notes, kept next to the bundled bridge as `mega.js.LEGAL.txt`) |
| [Node.js](https://github.com/nodejs/node) runtime, via [node-runtime / node-bridge](https://central.sonatype.com/artifact/io.github.fellow99/node-runtime) | Running the Eufy bridge on the TV | Node.js licence (MIT and others, see Node's LICENSE) |
| Node.js runtime for 32-bit boxes, from [nodejs-mobile](https://github.com/nodejs-mobile/nodejs-mobile) | Running the Eufy bridge on 32-bit TV boxes | Node.js licence and MIT |
| [ZXing](https://github.com/zxing/zxing) core | Drawing the sign-in QR code | Apache-2.0 |
| [AndroidX](https://developer.android.com/jetpack/androidx) (AppCompat, Preference, Core) | App screens and settings | Apache-2.0 |
| [Kotlin standard library](https://github.com/JetBrains/kotlin) | App code | Apache-2.0 |

Eufy is a trademark of Anker Innovations. This project is not affiliated with Eufy or Anker.
