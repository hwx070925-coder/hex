# 无名 Round27：完整 HTML 界面 + Android 模型档案持久化（未构建 APK）

这是一份**Android 源码工程**，不是已完成安装包。WebView 内已替换为《无名》完整对话格式释义增强版界面，并保留 `WumingNativeAI` JS 桥接；Android 原生端使用 `llama.kt`/llama.cpp 提供 GGUF 加载与流式输出，并将普通 AI 模型档案写入 App 私有 SharedPreferences。

## 已做
- 当前《无名》HTML加入“无名内置本地AI”模型预设。
- 原有云/API模型预设仍保留。
- JS桥接协议：选择GGUF、加载、卸载、状态、流式聊天、停止。
- Android Kotlin原型：文件选择、复制到App私有模型目录、加载llama.cpp、输出token回WebView。
- 目标ABI：arm64-v8a；初始推理先走CPU以稳定为主。

## 尚未完成/未验证
- 这份源码还没有在 Android SDK/NDK 环境编译，不能当作可安装 APK。完整 HTML 已嵌入 WebView，但 APK 构建、安装、退出重开持久化测试尚未完成。
- llama.kt 依赖及NDK源码需要通过git submodule取回并bootstrap。
- 原生库的构建兼容、iQOO 13实机加载和速度测试都还未验证。
- 该原型当前使用简化UI，后续需要将Native Activity/桥接融合进用户现有WebToApp APK或做正式新APK。

## Native engine dependency
`llama.kt` upstream: https://github.com/tensai-app/llama.kt
Apache-2.0. Upstream README documents Android arm64, JDK 21, NDK r27+, SDK 35 and GGUF inference API.

## Local build outline (developer)
1. Install Android SDK 35, NDK r27+, JDK 21.
2. Clone `llama.kt` into `libs/llama.kt`, initialize its submodules.
3. Run its `scripts/bootstrap.sh` to vendor llama.cpp.
4. Gradle sync and build `app`.

This outline is not a one-click user procedure yet; build instructions will be simplified once the prototype has been validated.

## Cloud build workflow (not yet validated)
A manual GitHub Actions workflow is included at `.github/workflows/android-build.yml`. Once this folder is pushed into a GitHub repository, open Actions → “Build Wuming local AI prototype” → Run workflow; it attempts to build and upload a debug APK artifact. This workflow has not yet been run and may need dependency/build fixes.

## 本轮工程加固（模型内存提示与导入保护）
- 模型导入采用 `.partial` 临时文件，检查 GGUF magic 后再重命名为正式模型文件；失败会清理临时文件。
- 重名模型不覆盖，自动添加序号。
- 导入过程保留至少 512 MB 存储空间，避免将设备空间写满。
- 加载前显示模型文件大小、粗略内存占用估计和系统可用内存；不足时警告但不强行阻止加载。
- WebView 禁用 Content URI 和 file URL 跨源访问，并限制非内置 asset 导航。
- 内存估计为启发式值，取决于模型架构、量化、上下文、KV cache 与运行时，不能代替实际内存测量。

## 本轮工程加固（推理任务与引擎生命周期）
- Native engine 的 load/free/chat 操作统一通过 Mutex 串行化，避免模型切换/卸载与生成同时操作底层实例。
- 任务先以 LAZY 方式创建、注册，再启动，降低任务登记与清理的竞态窗口。
- 同一时间只允许一个聊天生成任务；切换/卸载时只取消正在生成的聊天，不误取消其他管理任务。
- 停止生成会调用 native interrupt，并回传 cancelled 事件；网页端会清理对应待处理请求。
- 对输入角色、消息数量、消息长度、生成长度和温度做限制。
- 捕获内存不足错误并返回用户可理解的建议；关闭时避免在 Mutex 被占用时强行 free。
- 以上属于源码静态检查，仍需实际 Android 编译和设备测试验证 llama.kt API 与 native 行为。

## 本轮工程修复（加载进度与关闭时释放）
- 使用上游 `LoadProgressCallback` 回传权重读取百分比及上下文/预热阶段，网页状态行同步显示。
- 原生加载失败时附带上游 `lastLoadError()` 诊断信息（截断保护）。
- 修复 Activity 关闭时 Mutex 忙便跳过 `engine.free()` 的资源泄漏风险：取消/中断任务后，由独立清理作用域等待 Mutex 并释放 JNI 引擎。
- CI 补齐 host `glslc`、CMake、Android CMake 与 OpenCL stub 构建；锁定 llama.kt commit，添加 push 自动触发与诊断日志上传。Gradle 8.13 通过 `gradle/actions/setup-gradle@v4` 明确安装并缓存，避免 runner 未预装 `gradle` 命令导致早期失败。
- 模型加载回调读取协程任务状态，取消时可请求 native loader 中止；失败/取消会尝试释放部分初始化的 native handle，清空模型状态并发送取消事件。
- 这些改动仍未在 GitHub Actions runner 或 Android 设备上实际执行构建。


### 本轮新增
- 模型加载过程中可以点「取消加载」；取消按钮仅在加载期间出现。
- 原生请求在完成/失败/取消时会移除 Abort 监听，减少长时间聊天产生的事件监听残留。


## 最新修复记录（加载并发与APK原生库校验）
- 用户连续点击加载/切换模型时，会先取消旧加载任务并尝试中断原生加载，避免多个加载请求排队后依次执行。
- 卸载模型时也会先取消正在进行的加载。活动加载ID在任务结束时安全清理，避免旧任务清除新任务的状态。
- CI APK验证已针对上游 CMake 实际目标 `llamakt`，明确检查 `lib/arm64-v8a/libllamakt.so` 与 `libOpenCL.so`，并列出APK内所有arm64原生库。
- 取消操作仍需真实Android构建与设备测试验证；静态检查不能证明JNI取消一定及时生效。

### 本轮增量（本地运行参数可调）
- 在本地模型控制面板加入上下文 2048/4096/6144/8192、CPU线程自动/2/4/6/8、GPU卸载层数 0/1/4/8/16/32 选项。
- 设置保存于 WebView 本地存储，重启后保留。
- Kotlin桥接接收GPU层参数并限制在0–32；默认0保持CPU安全模式。GPU选项仅为实验入口，当前后端是否实际启用GPU及设备兼容性尚未验证，非0可能失败，不能承诺加速。
- 这是源代码增量，尚未编译成APK。


## Round13 APK交付增量
- Android Manifest 加入 INTERNET 权限，保留原本 cleartext 配置，以便用户配置的云/API端点正常访问；本地 GGUF 推理仍走 JNI。
- WebView 启用硬件加速。
- Android 版本号更新为 0.13.0-preview / versionCode 13。
- CI APK 文件名改为 `无名本地AI-round13-preview-arm64-debug.apk`，Artifact 名称和构建信息文件同步更新。
- 这些变更尚未经过真实 Android SDK/NDK 编译或手机安装测试。


## Round14 本轮变更

- 模型加载成功后读取 `LlamaEngine.activeBackend()` 并将实际后端名称显示在原生 AI 状态区，避免仅凭 GPU 层数设置误判 GPU 已启用。
- GitHub Actions push 构建不再限制 `main/master`，便于其他分支触发预览构建。
- 版本号：`0.14.0-preview`。
- 仍需 GitHub Actions 实际构建和目标手机实测；本源码包本身不包含 APK。


## Round15 APK交付命名修复
- Android 版本号更新为 0.15.0-preview / versionCode 15。
- APK 文件名、Actions Artifact 名称与构建信息统一为 round15，修复上一版 APK 内容命名 round14 但 Artifact 仍叫 round13 的不一致。
- 本轮未执行真实 Android 编译；交付名称修复不代表 APK 已构建成功。


## Round16 交付说明更新
- APK 与 Artifact 命名统一为 round16 / 0.16.0-preview。
- 安装说明更正旧版本残留，并提供 Artifact 下载、解压和安装提示。
- GitHub Actions 在结束后写入构建摘要，区分成功 APK 与失败诊断日志。
- 本轮未实际运行 Android 构建。


## Round17 增量
- 将 Android `versionCode` 与 `versionName` 统一更新为 17 / `0.17.0-preview`（修正 Round16 工作流命名与 Gradle 版本号不一致）。
- GitHub Actions APK 文件名、Artifact 名、构建摘要、安装说明统一改为 Round17。
- 静态安全检查同步更新为 Round17 标识。
- 尚未运行 Android SDK/NDK 实际构建，未生成 APK，也未进行手机实测。


## Round27 模型档案持久化加固
- 原生模型档案读取异常/JSON 损坏时进入只读保护，禁止自动用空档案覆盖原始数据。
- 原生存储确认可读后才允许首次从 localStorage 迁移；保存失败后锁定后续自动写入。
- 普通模型档案与当前档案 ID 作为单一 JSON bundle 同步提交到 App 私有 SharedPreferences；localStorage 仅作兼容备份。
- 备份导入会同步写入原生档案；原生存储处于只读保护时拒绝导入覆盖。
- JavaScript 静态语法、ZIP 完整性已检查；仍需 GitHub Actions 构建及 Android 真机退出/清后台/重开测试。


## Round27 构建交付一致性修正
- GitHub Actions 的 APK 文件名、Artifact 名、构建摘要和安装说明统一为 Round27 / `0.27.0-preview`。
- 构建完成后会比较 APK 内 `assets/index.html` 与本次源码 HTML 的 SHA-256，防止 APK 打包了旧页面。
- 增加原生档案诊断、备份导入/导出桥接存在性检查。
- 此次只修正构建配置和静态检查，不代表已经执行远程构建或手机验收。