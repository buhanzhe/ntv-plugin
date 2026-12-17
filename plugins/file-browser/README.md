# 文件浏览频道插件

原生独立 JAR 插件，支持 Android 4.0 / API 14 及以上，适配目标包括 Android 4.0.4 / API 15。入口 `FileBrowserPlugin.create()` 返回单个 View，不注册 Activity、Service 或 WebView。

## 使用

- **本机 / 外接存储**：浏览本机存储及系统已挂载、应用可读的 U 盘和移动硬盘。插拔设备后点击“刷新”。文件夹排在前面，可打开图片、音乐和视频。
- **按需授权**：点击本机目录后，缺少读取权限才弹出系统授权。拒绝后直接显示“允许访问”和“选择文件夹”；只有需要时才出现“打开设置”。不再单独进入权限管理页，也不混入 SMB 权限。
- **选择视频**：调用系统文件选择器；设备需要安装能处理该请求的文件管理器。
- **添加文件夹**：Android 5.0+ 点击侧栏“添加文件夹”直接打开系统目录选择器，选定后立即浏览，并记住对应本机/外接存储页中的读取授权。以后无需再次授权整个存储空间。Android 4.0.4 继续直接浏览已挂载目录。
- **SMB** 支持 SMB 2.0.2 至 3.1.1 和 SMB 3 AES-CMAC 签名。选择设备会直接打开免密共享或复用已保存的账号。连接失败只显示提示。选择“手动连接”可以指定路径和端口，例如 `smb://192.168.1.10:1445/共享名/`。不支持 SMB 1 或强制传输加密的共享。
- **Android 17**：当系统与宿主 targetSdk 均为 37+，扫描/连接前请求宿主已声明的 `ACCESS_LOCAL_NETWORK`。宿主未声明时显示升级提示；插件 JAR 不能替宿主修改 Manifest。视频权限和系统目录授权可分别使用，界面适配系统边缘留白。局域网权限条件见 [Android 官方说明](https://developer.android.com/privacy-and-security/local-network-permission)。
- 遥控器上下选择、确定进入或播放、返回逐级退出并恢复原卡片焦点。网格左边缘进入侧栏，侧栏向右返回网格；授权/连接/扫描/播放页隐藏背景焦点。播放时确定暂停/继续、左右跳转 10 秒，菜单键或向下键聚焦播放控件；进度条获得焦点后左右同样跳转 10 秒。触摸控制条可拖动进度。

SMB **边读边播**，不先下载完整视频、不写视频缓存。每次播放创建仅监听 `127.0.0.1`、带随机路径令牌的 HTTP 流式代理。支持 HEAD、单段 Range、尾段和开放范围，随机读取直接定位远端文件。每连接 64 KiB 缓冲、最多四条传输连接。停止、返回或退出插件时关闭代理；SMB 请求超时为 8–10 秒。后台暂停视频，回前台恢复此前正在播放的视频。

播放器复用“网页电视”的原生 `VideoControlsOverlay` 控制层，支持进度拖动、亮度/音量手势与遥控器。底层解码使用 API 14 已有的系统 `VideoView` / `MediaPlayer`，视频容器和编码支持取决于设备系统解码器；插件不会把扩展名识别当作解码能力保证。Android 4.x 的 USB 文件系统支持及挂载权限取决于电视/盒子 ROM；应用不能访问系统未挂载或未授权的设备。新系统可改用“选择目录”授权。

“手动连接”默认只显示地址。需要账号时主动展开“账号设置”，勾选“记住密码”并成功连接后才保存。密码按主机和端口分别加密保存在应用私有数据中。Android 4.3 及以上使用系统密钥库保护密钥，旧系统使用应用私有存储。取消勾选可清除已保存的账号。

网络共享优先显示最近成功访问的 8 个服务器和端口。仅在当前网络为 Wi-Fi 时自动扫描。先检测最近连接，再检查最近发现过的服务（上限 32 个，未连接也会记住），最后扫描其余地址。仅发现过的服务需再次探测成功才显示。页面停留期间每轮完成 15 秒后只复查最近连接。离线记录保留，可直接重试。长按最近连接并确认，可移除该条记录及对应的已保存账号。跨网段地址和域名由用户点按检查。在线只表示端口可达，实际权限以读取目录为准。

自动发现只检查当前 Wi-Fi IPv4 子网的 TCP 445 和 1445，较大网段限制在本机所在的 /24。切到移动网络、有线网络或断网时停止扫描，仍可手动输入地址。用户选择未指定端口的私网 IP 时，如果 445 无法提供免密共享，会再尝试 1445。指定端口或使用账号时只连接指定服务。

## 玻璃界面与旧系统性能

深蓝渐变背景、通透侧栏和蓝色立体图标，按用户参考图实现。图标与文字使用独立布局和 9dp 标题间距，卡片图标等比绘制，与标题共用左边线，标题和说明基线统一。

- 256×144 静态背景只生成一次并作为不透明纹理复用，不做实时模糊或背景采样。
- 四类 224×196 透明图标缓存复用；背景和图标总像素内存约 0.81 MiB。
- 卡片复用视图，文本裁切与图标布局在绑定/尺寸变化时计算；不在 `onDraw` 中新建材质、文字或位图。
- 本机、授权目录和 SMB 支持图片及视频缩略图。只为可见的卡片后台解码，尺寸上限为 320 像素，缓存上限为 5 MiB。
- 确定键打开图片，左右方向键切换同一目录下的图片。
- Android 6.0 及以上可按需读取 SMB 视频来抽帧。更早的系统只为 3 MiB 以内的 SMB 视频暂存抽帧，无法生成缩略图时显示类型图标。
- 控制层隐藏或后台时停止刷新；4.0.4 加载转圈按约 32ms 间隔，仅在加载界面可见时运行。
- 原生控制层来源与原文件 SHA-256 在 `shared-controls.json` 中记录；独立插件携带同源代码，不要求更新宿主 APK。

## 构建与导入

```powershell
python plugins/file-browser/build.py --sdk D:/android/sdk --java-home C:/path/to/jdk8
```

需要 Python 3.9+、JDK 8+ 和 Android SDK android-30 / build-tools 30.0.3。自动下载并校验 Android API 14 平台及固定 SHA-256 的依赖。基础入口另外使用 API 14 存根编译，现代存储方法保留在受版本判断保护的单独类中，R8 `--min-api 14` 生成 DEX。

`backport.py` 在构建时将 jcifs-ng 中旧系统缺少的 `Objects`、`StandardCharsets` 改为插件内兼容实现，将 `AutoCloseable` 接口改为旧系统已有的 `Closeable`。这些修改及第三方许可见 NOTICE。下载的原始依赖保留不变。另将旧系统不提供的 Cp850 默认 OEM 探测替换为 US-ASCII；SMB1 禁用，SMB2 路径继续使用 Unicode。

输出：`dist/file-browser.jar`、`dist/file-browser.sha256`、`dist/example.m3u`。本仓库的 [example.m3u](dist/example.m3u) 已配置在线 JAR 和 SHA-256，可在 nTv 导入其原始文件 URL。自行部署时替换 JAR 的 HTTPS 地址，保留对应构建的 SHA-256。

## 验证

```powershell
python plugins/file-browser/tests/run.py
# 额外的真实 SMB2 回环服务器验收，在隔离 Python 环境中安装：
pip install -r plugins/file-browser/tests/requirements.txt
python plugins/file-browser/tests/run.py --smb
# 免密码共享：
python plugins/file-browser/tests/run.py --smb --guest
python plugins/file-browser/tests/verify_artifact.py
```

测试实际 HTTP 套接字、Range/HEAD、非法范围、令牌、请求方法、只读取请求字节及关闭端口和文件句柄；SMB 测试使用账号认证，读取含中文和空格的文件名，核对远端随机读取的字节。固定 Impacket 0.12.0；较新版本的回环服务在本测试中出现会话签名互通失败，生产插件保留签名校验。

v1 已在三星 SM-G3608（Android 4.4.4 / API 19）使用独立测试 APK 加载当时的 JAR，验证本机目录/过滤、640×360 H.264/AAC 实际解码、时钟推进、遥控器暂停继续/跳转、前后台恢复，以及经局域网 SMB2 账号认证后读取中文文件名、实际播放和关闭端口。限速 SMB 服务在出现播放画面时仅传输约 1.90 MB，文件总大小约 11.80 MB，确认无需完整下载才开始播放。详见 [真机验证记录](VALIDATION.md)。

真机测试后将 SMB 初始化移入后台，修复 Dalvik EnumSet 依赖的枚举反射方法被裁剪，以及 Android 系统 BC 包同名且缺少 MD4 的问题。加密依赖迁入插件私有包，以私有 Provider 提供 NTLM MD4 和 SMB3 AES-CMAC，不修改系统的加密 Provider。

测试入口（先使用 FFmpeg 生成 `.codex-tmp/file-browser/fixture/sample.mp4`，至少 40 秒 H.264 Baseline/AAC）：

```powershell
python plugins/file-browser/tests/build_device_probe.py
adb -s 设备序列号 install -r .codex-tmp/file-browser/device/probe.apk
python plugins/file-browser/tests/run_device.py --serial 设备序列号 --host 电脑局域网IP
# 使用免密测试共享：追加 --guest
# 4.0.4 的 600 项目录与绘制/主线程响应观测：追加 --perf
```

设备需能访问电脑 TCP 39628，且电脑 TCP 445 服务可用于扫描验证；测试输出在 `output/file-browser/`，包含结果、画面和实际 SMB 读取字节统计。探针测试本机选择时提供固定测试文件，不将其算作系统文件选择器验收。

历史版本 v5 已在 Android 17 / API37 真机（targetSdk37 探针）通过真实视频权限拒绝/允许、本机播放、系统目录授权、重启恢复、遥控器及 8 项 Impacket/Samba 测试。免密和账号 SMB2 经真实 Wi-Fi 局域网播放；Samba 2.0.2/2.1/3.0/3.1.1 经隔离回环服务验证，SMB3 强制签名通过。SMB1 和强制加密共享按预期拒绝。

同一 v5 JAR 在用户 Android 9 模拟器通过真实系统目录选择、持久授权/进程重启、受限存储下播放、遥控器及 8 项 SMB 测试；4.0.4 真机通过本机/免密 SMB2 播放回归。Android 9 模拟器将存储权限视为安装时授权，未实际弹出运行时拒绝/允许对话框，AppOps 与目录授权路径已验证。Android 7.1 本轮按用户要求暂缓；实体 USB 插拔、Windows/NAS 厂商设备未实测。独立插件测试不代替完整宿主验收。

Android 4.0.4（GT-N7005 / API 15）已完成本机、免密 SMB2 实际播放与性能观测，详见 [验证记录](VALIDATION.md)。软件绘制耗时及主线程排队间隔是测试观测，不是显示帧率或无卡顿承诺。

## 4.0.4 真机界面

来自 GT-N7005 的实际截图，仅旋转为横向展示；系统 CPU 叠层在截图时暂时隐藏，结束后恢复。

![媒体库](screenshots/browser.png)

![媒体文件](screenshots/media.png)

![SMB 自动发现](screenshots/discovery.png)

![网页电视控制层](screenshots/player.png)

## Android 9 与 SMB 矩阵复现

先按上文构建并安装探针，准备至少 40 秒的 H.264/AAC 视频；探针仅使用独立包和测试目录。

```powershell
python plugins/file-browser/tests/run_storage_device.py --serial 127.0.0.1:21503 --video C:/path/sample.mp4
# Windows + WSL Ubuntu-22.04（已安装 Samba），以及 requirements.txt 中的 Impacket 0.12.0：
python plugins/file-browser/tests/run_smb_matrix.py --serial 127.0.0.1:21503 --video C:/path/sample.mp4
# 仅复测指定案例：追加 --only impacket-guest,samba311-signed
```

Samba 使用临时配置、独立密码数据库和回环端口，不修改系统 SMB 配置；ADB reverse 连接这些临时服务，结束后移除。矩阵包含免密、错误密码后重试、中文/空格目录、自定义端口枚举、字节范围校验、实际解码/跳播和端口释放。失败预期用例为 SMB1-only 与强制加密共享。服务端 `smbstatus` 同时记录实际协商协议与签名算法。`run_storage_device.py` 调用真实系统选择器，以遥控器确定完成授权，第二进程在 AppOps 受限时重开已保存目录。

![Android 9 文件授权](screenshots/android9-access.png)

模拟器 ADB 截图在系统选择器返回后出现黑帧，未作为目录/播放器截图发布；解码尺寸、时钟及原生首帧回调由探针验证。

## v6 简化授权与 Android 17 真机界面

以下为 Xiaomi 15 Ultra / Android 17 的真实应用区域截图，使用系统 PixelCopy 捕获；标题、图标与文字间距均在真机核对。

![Android 17 简化访问提示](screenshots/android17-v6-access.png)

![Android 17 已添加文件夹](screenshots/android17-v6-directory.png)

```powershell
python plugins/file-browser/tests/build_device_probe.py --target-sdk 37
adb -s 设备序列号 install -r .codex-tmp/file-browser/device/probe.apk
python plugins/file-browser/tests/run_storage_device.py --serial 设备序列号 --video C:/path/sample.mp4
python plugins/file-browser/tests/run_smb_matrix.py --serial 设备序列号 --video C:/path/sample.mp4
# Impacket 两项改用真实局域网：追加 --lan-host 电脑局域网IP，并仅对测试手机开放对应临时端口。
```

v6 已验证 Android 17 真机的拒绝/重试、本机播放、添加文件夹、跨进程恢复和遥控器；`run_storage_device.py --phases cancel` 额外验证返回和取消选择器后不重复弹窗。

探针仅在测试包私有目录暂存并校验最终 JAR。测试自动处理本包的系统权限与目录选择，未修改正式 nTv 的数据。详细结果、适用条件和未覆盖范围见 [验证记录](VALIDATION.md)。
