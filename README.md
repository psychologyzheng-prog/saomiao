# 简扫PDF（纯离线安卓办公扫描工具）

专为日常办公打造的极简文档扫描应用，**无广告、无会员、无水印、无需联网、不依赖谷歌服务**，已针对小米 14 Pro（澎湃 OS / arm64-v8a）优化。

## 核心功能
- **拍照与相册多选导入**：CameraX 高清拍照（支持点击对焦、常亮补光灯/闪光灯）+ 系统相册批量导入。
- **自动切边 + 放大镜调角**：基于 OpenCV 自动识别文档四边，手动拖动四角时自动弹出局部放大镜和十字准星，不挡手指。
- **4 档办公画面强化**：
  1. **彩色增强（默认）**：基于光照背景估算去除手影和灯光发黄，纸底变白、文字变锐，同时**完整保留红公章与蓝字**。
  2. **高清黑白**：打印级清晰度，适合纯文字合同与资料。
  3. **文档灰度**：去阴影柔和灰度，适合表格和带底纹票据。
  4. **原图**：仅拉直裁切。
- **多页整理 & 无水印 A4 PDF 导出**：支持调序、旋转、删页、加页，导出标准 A4 无水印 PDF（自动保存到手机 `Download/简扫PDF/`，支持一键分享至微信/钉钉/飞书）。

---

## 电脑没装 Android Studio？3 分钟免费云端生成 APK

项目已内置 GitHub Actions 自动编译脚本（`.github/workflows/build-apk.yml`）：

1. 登录 [GitHub](https://github.com)，新建一个仓库（公开或私有均可，例如 `office-scanner`）。
2. 在本目录打开终端，推送代码到你的 GitHub 仓库：
   ```powershell
   git init
   git add .
   git commit -m "init office scanner"
   git branch -M main
   git remote add origin https://github.com/<你的用户名>/office-scanner.git
   git push -u origin main
   ```
3. 打开仓库页面的 **Actions** 标签页，等待约 2～4 分钟编译完成。
4. 点进最新的构建记录，在底部 **Artifacts** 处下载 `简扫PDF-APK` 压缩包，解压后得到 `简扫PDF-arm64.apk`。
5. 把 APK 发到小米 14 Pro 上直接点击安装即可（澎湃 OS 首次安装未知来源 APK 时，按系统提示允许安装即可）。

---

## 如果以后装了 Android Studio
直接用 Android Studio 打开本文件夹，等待 Gradle 同步完成后点击 **Build → Build Bundle(s) / APK(s) → Build APK(s)** 即可。
