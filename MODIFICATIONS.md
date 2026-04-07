# hapjs 源码修改记录

> 基于 [hapjs-platform/hapjs](https://github.com/hapjs-platform/hapjs) tag `1.30.0.1`
> 修改目的：在荣耀真机上编译运行 hapjs 引擎，并打通 Stetho 调试通道，支持外部工具获取快应用 VDom 树、页面路由、JS 执行等能力。

---

## 修改总览

共修改 **7 个文件**，解决 **6 个问题**。其中编译环境适配 4 处，签名统一 1 处，核心调试能力打通 2 处。

| # | 问题 | 影响 | 修改文件 |
|---|------|------|---------|
| 1 | Maven 依赖仓库失效 | 编译失败 | `mockup/.../build.gradle`、`debug/shell/.../build.gradle` |
| 2 | NDK 版本不兼容 | 编译失败 | `inspector/build.gradle`、`widgets/build.gradle` |
| 3 | 版本号过低 | RPK 拒绝运行 | 编译参数（无需改代码） |
| 4 | 调试器与运行时签名不一致 | IPC 通信失败 | `debug/shell/.../app/build.gradle` |
| 5 | Stetho 调试通道未开放 | 无法外部访问调试信息 | `V8Inspector.java` |
| 6 | `/runtime` JS 执行端点不可用 | 无法执行 JS | `CDPHttpSocketLikeHandler.java` |

---

## 问题一：Maven 依赖仓库失效

### 现象

```
Could not find com.facebook.yoga:yoga:1.5.0
Could not find com.tencent:mmkv:1.2.1
```

### 根因

hapjs 项目的 Maven 仓库只配置了 `google()` 和 `jcenter()`。JCenter 于 2021 年停止服务，大量旧版本 Java 包（yoga 1.5.0、mmkv 1.2.1 等）已无法从公共仓库下载。`mavenCentral()` 上也没有这些特定版本。

### 解决方案

在两个项目的 `build.gradle` 的 `allprojects.repositories` 中添加阿里云 Maven 镜像（缓存了 JCenter 的历史包）和 `mavenCentral()`。

### 修改文件

**文件 1：`mockup/platform/android/build.gradle`**

```groovy
// 修改前（第 39-41 行）
allprojects {
    repositories {
        ...
        google()
        jcenter()
    }
}

// 修改后
allprojects {
    repositories {
        ...
        google()
        mavenCentral()
        maven { url 'https://maven.aliyun.com/repository/jcenter' }
        maven { url 'https://maven.aliyun.com/repository/public' }
        jcenter()
    }
}
```

**文件 2：`debug/shell/android/build.gradle`**

```groovy
// 修改前（第 34-35 行）
jcenter()
google()

// 修改后
google()
mavenCentral()
maven { url 'https://maven.aliyun.com/repository/jcenter' }
maven { url 'https://maven.aliyun.com/repository/public' }
jcenter()
```

---

## 问题二：NDK 编译不兼容

### 现象

```
NDK is missing a "platforms" directory.
NDK not configured.
```

### 根因

项目使用 AGP 3.4 + Gradle 5.2.1，要求旧版 NDK 目录结构（包含 `platforms/` 目录）。本机安装的 NDK 27 采用了新的目录布局，两者不兼容。

受影响模块：
- **inspector 模块**：通过 `ndkBuild` 编译 `libinspector.so`（V8 Inspector 的 JNI 桥接层）
- **widgets 模块**：通过 `cmake` 编译 `libcanvas.so`（Canvas 渲染的 native 实现）

### 解决方案

从 hapjs 官方 [Release APK（v1.30.0.1）](https://github.com/hapjs-platform/hapjs/releases/tag/1.30.0.1) 中解压提取预编译的 `.so` 文件，放到对应模块目录，同时注释掉 `externalNativeBuild` 配置跳过 NDK 编译。

#### 步骤 1：提取预编译 .so

```bash
# 下载 Release APK
curl -L -o platform.apk \
  "https://github.com/hapjs-platform/hapjs/releases/download/1.30.0.1/hapjs_platform_preview_release_v1.30.0.1.apk"

# 解压 native 库
unzip platform.apk "lib/*"

# 复制 libinspector.so 到 inspector 模块
mkdir -p debug/engine/android/inspector/src/main/libs/{arm64-v8a,armeabi-v7a,x86,x86_64}
cp lib/arm64-v8a/libinspector.so   debug/engine/android/inspector/src/main/libs/arm64-v8a/
cp lib/armeabi-v7a/libinspector.so debug/engine/android/inspector/src/main/libs/armeabi-v7a/
cp lib/x86/libinspector.so         debug/engine/android/inspector/src/main/libs/x86/
cp lib/x86_64/libinspector.so      debug/engine/android/inspector/src/main/libs/x86_64/

# 复制 libcanvas.so 到 widgets 模块
mkdir -p core/runtime/android/widgets/src/main/jniLibs/{arm64-v8a,armeabi-v7a}
cp lib/arm64-v8a/libcanvas.so   core/runtime/android/widgets/src/main/jniLibs/arm64-v8a/
cp lib/armeabi-v7a/libcanvas.so core/runtime/android/widgets/src/main/jniLibs/armeabi-v7a/
```

#### 步骤 2：修改构建配置

**文件 3：`debug/engine/android/inspector/build.gradle`**

```groovy
// 修改前（第 21-28 行）
externalNativeBuild {
    ndkBuild {
        path 'src/main/jni/Android.mk'
    }
}

// 修改后
// externalNativeBuild disabled - using prebuilt .so from release APK
// externalNativeBuild {
//     ndkBuild {
//         path 'src/main/jni/Android.mk'
//     }
// }
```

**文件 4：`core/runtime/android/widgets/build.gradle`**

```groovy
// 修改前（第 27-46 行）
android {
    defaultConfig {
        ndk { abiFilters 'armeabi-v7a', 'arm64-v8a' }
        externalNativeBuild {
            cmake {
                cppFlags '-std=c++11'
                arguments '-DANDROID_TOOLCHAIN=clang', '-DANDROID_STL=c++_static'
            }
        }
    }
    externalNativeBuild {
        cmake { path 'CMakeLists.txt' }
    }
}

// 修改后
android {
    defaultConfig {
        ndk { abiFilters 'armeabi-v7a', 'arm64-v8a' }
    }
    sourceSets {
        main { jniLibs.srcDirs = ['src/main/jniLibs'] }
    }
    // externalNativeBuild disabled - using prebuilt .so from release APK
    // externalNativeBuild {
    //     cmake { path 'CMakeLists.txt' }
    // }
}
```

---

## 问题三：版本号过低

### 现象

RPK 安装到运行时后提示"版本太低，需要 1080 版本"，快应用拒绝运行。

### 根因

hapjs 的版本号通过 `git describe --tags` 在 `version.gradle` 中动态计算。在 `git checkout 1.30.0.1` 的 detached HEAD 状态下，Gradle daemon 的工作目录可能不在 git 仓库根目录，导致 `git describe` 失败，回退到硬编码的默认值 `1.5.0.0`（平台版本号 1050）。

测试用的 10 个 RPK 文件最低要求平台版本 1070-1120：

| RPK | minPlatformVersion |
|-----|--------------------|
| 心理测评 | 1070 |
| 实况气象、浩文书阁、海乐天气等 | 1080 |
| 买乐多 | 1100 |
| 月相记 | 1102 |
| 梦幻星空壁纸 | 1120 |

### 解决方案

编译时通过 Gradle 系统属性 `-D` 强制指定版本号，无需修改源码：

```bash
./gradlew assemblePhoneDebug \
  -DappVersionTag=1.30.0.1 \
  -DappVersionBranch=master

# 输出：
# app versionCode is 13000101
# platform versionCode is 1300   ← 满足所有 RPK 要求
# platform versionName is 1.30
```

版本号计算公式（`version.gradle`）：
- `versionCode = major * 10000000 + minor * 100000 + patch * 10000 + build * 100 + rc`
- `platformVersionCode = versionCode / 10000`
- 1.30.0.1 → `1*10000000 + 30*100000 + 0*10000 + 1*100 + 1 = 13000101` → 平台版本 `1300`

---

## 问题四：调试器与运行时 IPC 通信失败

### 现象

调试器中点击"本地安装"后一直卡在"本地安装中..."状态，RPK 无法被安装到运行时引擎。

### 根因

`mockup`（运行时）和 `debugger`（调试器）是两个独立的 Gradle 项目。编译时：
- mockup 使用项目内置的 `app/debug.keystore` 签名（在 `build.gradle` 的 `signingConfigs.core` 中配置）
- debugger 的 debug buildType 没有指定 `signingConfig`，默认使用系统的 `~/.android/debug.keystore`

两者签名不一致：

| APK | SHA1 指纹 |
|-----|-----------|
| mockup | `5E:8F:16:06:2E:A3:CD:2C:4A:0D:54:78:76:BA:A6:F3:8C:AB:F6:25` |
| debugger | `FC:42:9F:31:14:F2:AF:82:DB:E7:F4:26:85:46:9A:10:D0:21:C2:82` |

hapjs 的 `DebugService`（在 mockup 运行时中）声明了 `signature` 级别的权限保护。Android 系统要求 IPC 调用方（debugger）与服务方（mockup）的签名**完全一致**才允许 `bindService()` 成功。签名不匹配导致绑定静默失败，调试器无法与运行时通信。

### 解决方案

#### 步骤 1：复制 keystore

将 mockup 的 `debug.keystore` 复制到 debugger 项目中：

```bash
cp mockup/platform/android/app/debug.keystore debug/shell/android/app/debug.keystore
```

#### 步骤 2：修改签名配置

**文件 5：`debug/shell/android/app/build.gradle`**

```groovy
// 修改前（第 15-28 行）
signingConfigs {
    release {
        storeFile file("../debug-key.keystore")
        storePassword "android"
        keyAlias "androiddebugkey"
        keyPassword "android"
    }
}
buildTypes {
    release {
        signingConfig signingConfigs.release
    }
}

// 修改后
signingConfigs {
    core {
        storeFile file("debug.keystore")       // 与 mockup 相同的 keystore
        storePassword "android"
        keyAlias "androiddebugkey"
        keyPassword "android"
    }
    release {
        storeFile file("../debug-key.keystore")
        storePassword "android"
        keyAlias "androiddebugkey"
        keyPassword "android"
    }
}
buildTypes {
    debug {
        signingConfig signingConfigs.core      // 新增：debug 构建使用统一签名
    }
    release {
        signingConfig signingConfigs.release
    }
}
```

### 验证

```bash
# 对比两个 APK 的签名指纹
keytool -printcert -jarfile mockup/.../app-phone-debug.apk | grep SHA1
# SHA1: 5E:8F:16:06:2E:A3:CD:2C:4A:0D:54:78:76:BA:A6:F3:8C:AB:F6:25

keytool -printcert -jarfile debug/shell/.../app-debug.apk | grep SHA1
# SHA1: 5E:8F:16:06:2E:A3:CD:2C:4A:0D:54:78:76:BA:A6:F3:8C:AB:F6:25
# ✅ 一致
```

---

## 问题五：Stetho 调试通道未开放

### 现象

快应用以调试模式运行后：
- `chrome://inspect/#devices` 能发现 `org.hapjs.mockup` 设备，但没有可 inspect 的页面
- 端口 39517 虽然在监听，但 `/pages`、`/runtime`、`/screen` 等端点不返回数据
- 无法通过外部工具获取 VDom 树、页面路由等调试信息

### 根因

hapjs 的调试架构分为两层：

| 端口/Socket | 所属模块 | 功能 |
|------------|---------|------|
| TCP 39517 | `debug/shell` Server.java | 调试器 HTTP 服务（`/update`、`/deviceinfo`） |
| Unix domain socket | `debug/engine` Stetho | CDP 调试端点（`/pages`、`/runtime`、`/screen`、DOM 等） |

CDP 端点注册在 Stetho 的 `DevtoolsSocketHandler` 上，通过 Unix domain socket 暴露。但 Stetho 的 socket 创建逻辑存在缺陷：

```java
// AddressNameHelper.java
public static String createCustomAddress(String suffix) {
    if (V8Inspector.getInstance().useLocalSocket()) {
        // 正确路径：创建 "hybrid_{进程名}_devtools_remote" Unix socket
        return PREFIX + ProcessUtil.getProcessName() + suffix;
    } else {
        // 错误路径：mRemoteAddr 默认值 "0"，生成无效地址 "socket://0"
        String addr = V8Inspector.getInstance().getRemoteAddr();
        return "socket://" + addr;
    }
}
```

`V8Inspector.java` 中：

```java
private boolean mUseLocalSocket = false;  // 默认走 TCP 模式
private String mRemoteAddr = "0";         // 默认地址无效
```

这两个字段在整个代码中**从未被赋值为有效值**，导致 Stetho 的 `LocalSocketServer` 绑定到无效地址 `"socket://0"`，socket 创建失败，外部工具无法连接。

### 解决方案

**文件 6：`debug/engine/android/inspector/src/main/java/org/hapjs/inspector/V8Inspector.java`**

```java
// 修改前（第 87 行）
private boolean mUseLocalSocket = false;

// 修改后
private boolean mUseLocalSocket = true;
```

修改后，Stetho 会创建名为 `@hybrid_org.hapjs.mockup:LauncherX_devtools_remote` 的 Unix domain socket（X 为进程编号），可通过 `adb forward` 访问。

### 验证

```bash
# 确认 socket 创建
adb shell "cat /proc/net/unix" | grep hybrid
# @hybrid_org.hapjs.mockup:Launcher3_devtools_remote  ✅

# 端口转发
adb forward tcp:9223 localabstract:hybrid_org.hapjs.mockup:Launcher3_devtools_remote

# 测试端点
curl http://127.0.0.1:9223/pages
# {"pages":[{"pageId":3,"name":"THome","path":"/THome"}]}  ✅

curl http://127.0.0.1:9223/screen
# {"screen":{"height":"1677.0834px","width":"750.0px"},...}  ✅

curl http://127.0.0.1:9223/json
# [{"type":"app","title":"快应用预览版 (powered by Stetho):Launcher3",...}]  ✅
```

---

## 问题六：`/runtime` JS 执行端点不可用

### 现象

通过 Stetho 的 `/runtime` 端点执行 JS 代码时：
- 返回空响应或 `V8ResultUndefined` 异常
- 连接被服务端主动关闭
- Logcat 显示 `message = null`

### 根因

`CDPHttpSocketLikeHandler.java` 中 `/runtime` 端点的实现有两个 bug：

#### Bug 1：参数获取方式失效

```java
// 第 119 行
String message = request.getFirstHeaderValue("message");
```

代码从 HTTP header `message` 中读取 JS 代码。但 Stetho 的 `LightHttpRequest` HTTP parser 实现中，自定义 header 的解析存在缺陷（可能与 header 名称大小写处理有关），`getFirstHeaderValue("message")` 始终返回 `null`。

Logcat 确认：
```
CDPSocketHandler: message = null
```

#### Bug 2：返回值类型不匹配

```java
// 第 121 行
V8Object object = v8.executeObjectScript("v = " + message);
```

使用 `executeObjectScript()` 要求 JS 表达式返回 `V8Object` 类型。对于基础类型表达式（如 `1+1` 返回 Number、`'hello'` 返回 String），V8 无法将其转为 `V8Object`，抛出 `V8ResultUndefined` 异常。异常未被捕获，导致 `Runnable` 在 JsThread 上崩溃，HTTP 响应未写入，连接被关闭。

### 解决方案

**文件 7：`debug/engine/android/inspector/src/main/java/org/hapjs/inspector/CDPHttpSocketLikeHandler.java`**

重写 `/runtime` 的处理逻辑（第 109-147 行）：

```java
// 修改前
} else if (PATH_RUNTIME.equals(path)) {
    RootView rootView = V8Inspector.getInstance().getRootView();
    if (rootView != null) {
        final JsThread mJsThread = rootView.getJsThread();
        Runnable r = new Runnable() {
            @Override
            public void run() {
                V8 v8 = mJsThread.getJsContext().getV8();
                String message = request.getFirstHeaderValue("message");  // Bug1: 返回 null
                V8Object object = v8.executeObjectScript("v = " + message);  // Bug2: 类型不匹配
                // ...后续 JSON.stringify 和响应
            }
        };
        HandlerUtil.postAndWait(mJsThread.getHandler(), r);
    }
}

// 修改后
} else if (PATH_RUNTIME.equals(path)) {
    RootView rootView = V8Inspector.getInstance().getRootView();
    if (rootView != null) {
        final JsThread mJsThread = rootView.getJsThread();
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    V8 v8 = mJsThread.getJsContext().getV8();

                    // 修复1：优先从 URL query parameter 读取，兼容 header 方式
                    String code = request.uri.getQueryParameter("code");
                    if (code == null || code.isEmpty()) {
                        code = request.getFirstHeaderValue("message");
                    }
                    Log.d(TAG, "runtime code = " + code);

                    if (code == null || code.isEmpty()) {
                        setSuccessfulResponse(response,
                            LightHttpBody.create(
                                "{\"error\":\"no code param\"}",
                                "application/json"));
                        return;
                    }

                    // 修复2：用 IIFE 包装 + executeStringScript
                    // 确保任何类型的返回值都被 JSON.stringify 序列化为 String
                    String jsCode = "(function(){try{var __r__=("
                        + code
                        + ");return JSON.stringify(__r__)}catch(e)"
                        + "{return JSON.stringify({error:e.message})}})()";
                    String result = v8.executeStringScript(jsCode);
                    Log.d(TAG, "runtime result = " + result);

                    setSuccessfulResponse(response,
                        LightHttpBody.create(result, "application/json"));

                } catch (Exception e) {
                    // 修复3：顶层异常兜底，防止崩溃导致连接断开
                    Log.e(TAG, "runtime error", e);
                    setSuccessfulResponse(response,
                        LightHttpBody.create(
                            "{\"error\":\"" + e.getMessage() + "\"}",
                            "application/json"));
                }
            }
        };
        HandlerUtil.postAndWait(mJsThread.getHandler(), r);
    }
}
```

**修改要点：**

1. **参数来源**：优先从 URL query parameter `code` 读取（`/runtime?code=1+1`），兼容原有的 header 方式
2. **执行方式**：将用户代码包装在 IIFE 中，用 `JSON.stringify` 序列化返回值，再通过 `executeStringScript()` 执行，确保无论 JS 返回什么类型都能安全转为 String
3. **异常处理**：添加 try-catch 兜底，JS 运行时异常不会导致连接断开，而是返回 JSON 格式的错误信息

### 验证

```bash
# 基础运算
curl "http://127.0.0.1:9223/runtime?code=1%2B1"
# 2  ✅

# 字符串
curl "http://127.0.0.1:9223/runtime?code=%27hello%27"
# "hello"  ✅

# 全局对象枚举
curl "http://127.0.0.1:9223/runtime?code=Object.keys(this).slice(0,5)"
# ["Connection","compileAndRunScript","readResource","callNative","getPageElementViewId"]  ✅

# 错误处理
curl "http://127.0.0.1:9223/runtime?code=undefinedVar.prop"
# {"error":"undefinedVar is not defined"}  ✅
```

---

## 编译与安装命令

### 环境要求

| 依赖 | 版本 |
|------|------|
| JDK | 8（AGP 3.4 要求 `tools.jar`，JDK 9+ 已移除） |
| Android SDK | compileSdk 29、buildTools 29.0.2 |
| Node.js | 任意版本（框架 JS 编译需要） |

### 编译命令

```bash
export JAVA_HOME=$(/usr/libexec/java_home -v 1.8)
export ANDROID_HOME=~/Library/Android/sdk

# 编译运行时
cd hapjs/mockup/platform/android
./gradlew assemblePhoneDebug -DappVersionTag=1.30.0.1 -DappVersionBranch=master
# 产物: app/build/outputs/apk/phone/debug/app-phone-debug.apk

# 编译调试器
cd hapjs/debug/shell/android
./gradlew assembleDebug -DappVersionTag=1.30.0.1 -DappVersionBranch=master
# 产物: app/build/outputs/apk/debug/app-debug.apk
```

### 安装命令

```bash
adb install -r -d app-phone-debug.apk   # 运行时
adb install -r app-debug.apk             # 调试器
```

### 调试连接

```bash
# 1. 在调试器中"开始调试"启动快应用（需要 mock npm server 或 adb reverse）

# 2. 查找 Stetho socket
adb shell "cat /proc/net/unix" | grep hybrid
# @hybrid_org.hapjs.mockup:LauncherX_devtools_remote

# 3. 端口转发
adb forward tcp:9223 localabstract:hybrid_org.hapjs.mockup:LauncherX_devtools_remote

# 4. 使用
curl http://127.0.0.1:9223/pages          # 页面路由
curl http://127.0.0.1:9223/screen          # 屏幕尺寸
curl http://127.0.0.1:9223/runtime?code=1+1  # JS 执行

# WebSocket CDP（DOM 树等）
wscat -c ws://127.0.0.1:9223/inspector --no-check
> {"id":1,"method":"DOM.enable"}
> {"id":2,"method":"DOM.getDocument","params":{"depth":5}}
```

---

## 修改文件清单

| # | 文件路径 | 修改类型 | 对应问题 |
|---|---------|---------|---------|
| 1 | `mockup/platform/android/build.gradle` | 添加 Maven 仓库 | #1 |
| 2 | `debug/shell/android/build.gradle` | 添加 Maven 仓库 | #1 |
| 3 | `debug/engine/android/inspector/build.gradle` | 禁用 ndkBuild | #2 |
| 4 | `core/runtime/android/widgets/build.gradle` | 禁用 cmake + 添加 jniLibs | #2 |
| 5 | `debug/shell/android/app/build.gradle` | 统一 debug 签名配置 | #4 |
| 6 | `debug/engine/android/inspector/src/main/java/org/hapjs/inspector/V8Inspector.java` | `mUseLocalSocket = true` | #5 |
| 7 | `debug/engine/android/inspector/src/main/java/org/hapjs/inspector/CDPHttpSocketLikeHandler.java` | 重写 `/runtime` 端点 | #6 |

### 新增文件

| 路径 | 说明 |
|------|------|
| `debug/engine/android/inspector/src/main/libs/{abi}/libinspector.so` | 从 Release APK 提取 |
| `core/runtime/android/widgets/src/main/jniLibs/{abi}/libcanvas.so` | 从 Release APK 提取 |
| `debug/shell/android/app/debug.keystore` | 从 mockup 复制，统一签名 |
