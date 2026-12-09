# 技术验证程序

> 免 Root 独立虚拟屏方案的验证程序，不是正式实现。验证结果见 [docs/validation/vd-poc.md](../docs/validation/vd-poc.md)；M0 自连拉起的验证 App 在 [`m0-selflaunch/`](m0-selflaunch/README.md)。

## 目录

- `daemon/VdPoc.java`：shell 守护进程（`app_process` 入口）。建屏、IME 策略、反射注入触控、截图、Binder 桥（STAT / CREATE_VD(客户端 Surface) / START）、LocalSocket 调试通道（只供 shell 客户端使用）
- `daemon/soak.sh`：设备端浸泡脚本
- `probe/`：普通 App 侧探针（LocalSocket、`adb_wifi_enabled` 切换、NSD、Binder 接收、Surface 交接、关 USB 调试存活测试）
- `build.sh`：不依赖 Gradle 的构建脚本（javac + d8 + aapt2 + apksigner）

## 复现

```bash
./build.sh
adb shell mkdir -p /data/local/tmp/vdpoc
adb push out/vdpoc.dex /data/local/tmp/vdpoc/vdpoc.dex
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex setsid app_process / VdPoc server 1280 720 160 fd4b </dev/null >/data/local/tmp/vdpoc/log.txt 2>&1 &'
adb shell 'am start --display $(cat /data/local/tmp/vdpoc/display_id) -f 0x10000000 -n com.autonavi.minimap/com.autonavi.map.activity.SplashActivity'
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc client "tap 640 360"'
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc client shot'
adb shell 'CLASSPATH=/data/local/tmp/vdpoc/vdpoc.dex app_process / VdPoc client quit'
```

注意：退出守护进程时虚拟屏会被移除（`DESTROY_CONTENT_ON_REMOVAL`），上面运行的高德 Activity 会被销毁。
