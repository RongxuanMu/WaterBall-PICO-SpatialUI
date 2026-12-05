# 水球 Water Ball

A floating blob of water for your real room, built on the **PICO Spatial SDK** for PICO Space Pro.
Grab it, pull it, throw it, poke it. It splashes onto your real sofa, desk and floor. There is also a fried-egg version 🍳

Available now in the **PICO VibeLab** app: open VibeLab on PICO Space Pro and search "水球 / Water Ball".

![Water Ball on PICO VibeLab](docs/vibelab.jpg)

## Features

- **Hands only**: push, grab and scoop the water with your hands, or look at it and pinch to grab.
- **Physics toys**: toggle gravity / zero-g, *Splash* to burst it, *Gather* to pull it back together, *Reset*.
- **Color presets**: clear water, colored water, and a yolk style.
- **Reads your room**: in Full Space it uses the room mesh and planes, so the water lands on real furniture; optional mesh / plane / label display and real-object occlusion.
- **Three spatial forms**: Window, Volume and Full Space.

## Build

Requirements: Android Studio with AGP 8.13, JDK 17, Android SDK 35, a PICO device running PICO OS 6 (or the PICO emulator).

```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Dependencies (PICO Spatial SDK BOM 6.2.8) resolve from Maven Central and the public Volcengine Maven repository.
Release signing is optional: put a `keystore.properties` (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) next to the project; it is git-ignored.

## Code map

- `app/src/main/java/com/pocketworlds/app/water/`: water simulation (`WaterSim`), surface rendering, yolk, room mesh collision, sound.
- `app/src/main/java/com/pocketworlds/app/content/HomePage.kt`: control panel UI.
- `app/src/main/java/com/pocketworlds/app/platform/`: app entry and spatial setup.

## Known issues

- In Full Space mode, the app window can occlude the 3D water. This may be a current limitation of the PICO Spatial SDK; a fix is in progress.

This is a hobby project and still has a few rough edges. Issues and PRs are welcome.

## License

[MIT](LICENSE)

---

# 水球

一团漂浮的水，放进你真实的房间。基于 **PICO Spatial SDK** 开发，运行在 PICO Space Pro 上。伸手就能推、抓、捧、甩，会落在真实的沙发、桌面和地板上，还有煎蛋版本 🍳

现已上架 **PICO VibeLab**：在 PICO Space Pro 上打开 VibeLab，搜索「水球」即可。

已知问题：全空间（Full Space）模式下窗口会遮挡 3D 物体，可能是 Spatial SDK 当前的限制，正在尝试解决。欢迎提 Issue 和 PR。许可证：MIT。
