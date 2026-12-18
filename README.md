# AdBypassXposed

配合 LSPatch（本地模式）/ LSPosed 使用的 Xposed 模块，目标应用：`com.yuechangxiangv.app`（悦畅享 3.5.0）。

## 功能

- 激励视频（穿山甲 Pangle / 优量汇 GDT / 百度联盟）：拦截 `showRewardVideoAd` / `showAD` / `show`，不播放广告，直接回调奖励与关闭事件。
- 开屏 / 插屏：拦截 `showSplashAd` / `fetchAndShow` / `loadAndShow` / `show` 等，直接触发结束回调，不展示广告。
- `isReady` / `isValid` 强制返回 `true`，`loadAD` 直接回调 `onADLoaded`，避免按钮置灰。

所有广告类通过 hook `ClassLoader.loadClass` 感知（适配加固壳与插件 DexClassLoader 两种加载方式）。

## 构建

GitHub Actions 自动构建（`.github/workflows/build.yml`）：

- 推送 `main` 或手动触发 → 产出 `AdBypassXposed-debug.apk` 与签名后的 `AdBypassXposed-release.apk`（Actions → Artifacts）。
- 推送 `v*` 标签 → 额外自动发布到 Releases。

## 使用（LSPatch 本地模式，免 root）

1. 从 Actions Artifacts 或 Releases 下载 `AdBypassXposed-release.apk`。
2. 手机安装 [LSPatch](https://github.com/LSPosed/LSPatch)，打开「本地模式」。
3. 选择悦畅享原版 APK →「嵌入模块」勾选 `AdBypassXposed-release.apk` → 开始修补。
4. 安装修补后的 APK，启动即生效（日志标签 `[AdBypass]`，可在 LSPatch 日志中查看命中情况）。
