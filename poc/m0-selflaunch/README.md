# M0：不接电脑，自己配对、自连 adb、拉起守护进程

白皮书路线图 M0 的验证 App（包名 `dev.motodeck.m0`）。

## 流程

1. **配对（只做一次）**：
   > 小米 HyperOS：通知样式需为「原生样式」（设置 → 通知与控制中心 → 通知样式），否则通知里可能没有输入框。
   点「① 配对」→ 到「开发者选项 → 无线调试 → 使用配对码配对设备」→ 在通知栏输入框填 6 位配对码。App 用 mDNS 找 `_adb-tls-pairing._tcp` 端口，与 `127.0.0.1` 完成 SPAKE2 配对。
2. **拉起**：点「② 启动守护进程」：
   - 记账并按需临时打开调试开关（规则见白皮书 8.3）
   - mDNS 找 `_adb-tls-connect._tcp` 端口，TLS 自连 `127.0.0.1`
   - 首次授予自己 `WRITE_SECURE_SETTINGS`
   - `setsid app_process ... dev.motodeck.m0.daemon.DaemonMain <uid>`
   - 守护进程用显式广播（`setShareIdentityEnabled(true)`）送出 Binder，App 校验 `getSentFromUid() == 2000` 后握手
   - 断开 adb，恢复临时打开的无线调试
3. **检查**：「③ 检查状态」调用守护进程 `HELLO`。
4. **停止**：「④ 停止守护进程并恢复开关」，并恢复账上剩下的开关（USB 调试）。

守护进程每 2 秒扫描 `/proc` 找本 App 进程，App 被杀后重新打开会自动重新收到 Binder。日志：界面、logcat（tag `MotoDeckM0`）、守护进程输出 `/data/local/tmp/motodeck/daemon.log`。

## 构建

```bash
JAVA_HOME=/opt/homebrew/opt/openjdk@21 ./gradlew :app:assembleDebug
```

需要 `local.properties` 里的 `sdk.dir`。

## 密钥

adb 客户端 RSA-2048 私钥用 Android Keystore 中不可导出的 AES-256-GCM 密钥加密后保存在 App 私有目录（与 Shizuku 做法相同）。可在系统「无线调试 → 已配对的设备」里撤销 `MotoDeck-M0` 的信任。

## 验证结果（2026-12-09，小米 17 Pro / HyperOS，Android 16）

| 场景 | 结果 |
|---|---|
| 通知栏输入配对码配对 | ✅ 一次成功（HyperOS 需「原生样式」通知） |
| USB 开、无线开，自连拉起 | ✅ 5.1s；首次自动授予 WRITE_SECURE_SETTINGS；守护进程 uid 2000、PPID 1、cgroup `/system/uid_0/pid_<adbd>` |
| App 被 force-stop 后重开 | ✅ 2s 内重新收到 Binder，守护进程不受影响 |
| USB 开、无线关 | ✅ 5.8s；临时开无线 → 握手后恢复为关；守护进程存活 |
| **拔线，USB 与无线都关**（真正的无电脑场景） | ✅ 6.5s；临时开两个 → 握手后无线恢复为关、USB 留着保活；锁屏后守护进程持续存活约 2.5 分钟直到手动停止 |
| 停止并恢复 | ✅ SHUTDOWN 后 USB 调试自动关回 |

踩坑：`shell:` 命令里 `setsid app_process ... &` 后若 sh 立刻退出，adbd 清理进程组时后台子进程还没执行到 `setsid()`，会被连带杀掉（daemon.log 为空、logcat 无 ART 启动日志）。在同一条命令里轮询 `pidof` 直到守护进程出现再返回即可。

未验证：重启后（系统会关闭无线调试）能否直接拉起；只有 Wi-Fi 直连、没有连 Wi-Fi 时能否自连。
