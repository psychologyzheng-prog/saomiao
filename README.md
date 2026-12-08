# 简扫PDF（纯离线安卓办公扫描工具）

专为日常办公打造的极简文档扫描应用，**无广告、无会员、无默认水印、零联网权限、不依赖谷歌服务**，已针对小米 14 Pro（澎湃 OS / `arm64-v8a`）深度优化。

## 核心功能
- **多项目管理 & 拍照/相册批量导入**
  - 独立多项目持久化管理（支持重命名、删改页、排序、跨重启保存）。
  - CameraX 4:3 所见即所得取景（支持 15fps 实时金框边缘锁定、120Hz 平滑跟随、点击对焦、常亮补光/闪光灯、**极速连拍队列**）+ 系统相册批量多选导入。
- **高精度自动切边 + 放大镜微调**
  - 多策略 OpenCV 检测：白纸显著性中心 ROI 分割、装订翻折页折缝分离、缺角五边形直线延拓补全、Sobel 双通道梯度 + Huber 直线拟合精修、质心极角抗翻转排序。
  - 3D 透视比例还原（Zhang & He 单目投影长宽比校准）+ 正文行无偏自动水平纠偏 + 边缘漏底智能洁净。
  - 手动拖拽四角时顶部对侧自动弹出高精度放大镜与十字准星，完全不挡手指；支持调边撤销与防误触退出确认。
- **4 档办公画面强化（支持整项目一键统一滤镜）**
  1. **彩色增强（默认）**：分通道形态学光照估算强力去除手影和灯光发黄，纸底提纯白、文字锐利，同时**完整保留红公章与蓝黑签字**。
  2. **高清黑白**：打印级高对比清晰度，适合纯文字合同与资料。
  3. **文档灰度**：去阴影柔和灰度，适合带底纹表格与票据。
  4. **原图**：仅拉直裁切，保留原始色彩。
- **手写签字批注 & 真像素马赛克打码**
  - 底层零延迟落笔轨迹（红/黑/蓝三色办公墨水 + 三档粗细）与真实像素化马赛克涂抹脱敏，无损矢量保存，旋转页面时自动同步坐标并从原图无损重渲染。
- **身份证正反面 1:1 拼同一页 A4**
  - 内置身份证标准比例引导拍照与微调，一键合成 250 DPI 标准 A4 页面（支持 1:1 真实物理打印尺寸 / 放大排版、彩色去阴影 / 黑白复印风）。
- **原生无损 A4 PDF & 高清相册图片双格式导出**
  - 流式 PDF 1.4 `/DCTDecode` 原生 JPEG 直嵌引擎（高锐度零二次重编码损耗，多页合同体积小巧，适配微信/钉钉/飞书直发），最高支持 3000px 高清打印档位。
  - 默认纯净无水印；可选一键添加「日期 / 仅限内部归档 / 仅限办理业务使用」右下角或全页斜向平铺水印。
  - 自动写入系统 `Download/简扫PDF/`（PDF）或 `Pictures/简扫PDF/`（JPG）。

---

## 电脑没装 Android Studio？3 分钟免费云端生成 Release APK

项目已内置 GitHub Actions 自动化测试与 R8 瘦身打包脚本（`.github/workflows/build-apk.yml`）：

1. 登录 [GitHub](https://github.com)，新建一个仓库（公开或私有均可，例如 `office-scanner`）。
2. 在本目录打开终端，提交并推送代码到你的 GitHub 仓库：
   ```powershell
   git add .
   git commit -m "upgrade office scanner"
   git branch -M main
   git remote add origin https://github.com/<你的用户名>/office-scanner.git
   git push -u origin main
   ```
3. 打开仓库页面的 **Actions** 标签页，流水线会自动执行单元测试并编译 R8 优化版 Release APK（约 2～4 分钟）。
4. 点进最新的构建记录，在底部 **Artifacts** 处下载 `简扫PDF-APK` 压缩包，解压后得到可直接安装的 `简扫PDF-arm64.apk`。
5. 把 APK 发到手机上直接点击安装即可。

> 可选自定义签名：若希望使用自己的正式签名密钥，可在构建环境中配置 `RELEASE_KEYSTORE_PATH`、`RELEASE_KEYSTORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD` 环境变量；未配置时自动回退默认可安装签名。

---

## 本地 Android Studio 构建
直接用 Android Studio 打开本文件夹，等待 Gradle 同步完成后：
- 运行单元测试：`./gradlew testDebugUnitTest`
- 生成优化版安装包：**Build → Build Bundle(s) / APK(s) → Build APK(s)**（或 `./gradlew assembleRelease`）。
