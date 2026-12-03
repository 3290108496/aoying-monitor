# 熬鹰盯盘 Android App（CoinGlass 直连 + 点位强震动 + 熬鹰跟单）

本机**不需要**安装 Android Studio / JDK / Android SDK，直接用 GitHub Actions 2 分钟云端编译出 `.apk`。

## 零安装获取 APK（3 步）

1. 在 [GitHub](https://github.com/new) 新建一个**私有仓库（Private）**（免费），假设叫 `aoying-monitor`。
2. 在本机 `监测熬鹰` 目录打开终端执行（或用 GitHub Desktop 推送）：
   ```bash
   git init
   git add .
   git commit -m "init android app"
   git branch -M main
   git remote add origin https://github.com/<你的用户名>/aoying-monitor.git
   git push -u origin main
   ```
   > 无论你把整个 `监测熬鹰/` 推上去，还是只把 `android-app/` 单独推上去，`.github/workflows/build-apk.yml` 都已自动兼容。
3. 打开仓库页面的 **Actions** 标签 → 点进 **Build Android APK** → 等待约 2 分钟变绿 → 在页面最下方 **Artifacts** 点击下载 `aoying-monitor-debug-apk`，解压出 `app-debug.apk` 发到安卓手机安装即可。

## 手机安装后必做（保证息屏不断连 & 强震动）

1. 首次打开软件，允许**通知权限**。
2. 切到右下角 **「消息」** Tab：
   - 点 **「防杀后台白名单」**，允许忽略电池优化。
   - 点 **「测通知+强震」** 验证锁屏横幅和手机震动是否正常。
   - 震动波形可选 **强脉冲连震 5 次** 或 **闹钟级持续震动**（持续震动可在通知栏或软件内点「停止震动」关闭）。
3. 切到 **「熬鹰」** Tab：若拉取遇到币安 WAF 拦截，点右上角 **「同步币安Cookie」** 在内置页面登录或过一次校验，点「完成同步」即可自动复用登录态。
