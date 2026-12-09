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

## 验证结果

见 [docs/validation/m0-selflaunch.md](../../docs/validation/m0-selflaunch.md)。
