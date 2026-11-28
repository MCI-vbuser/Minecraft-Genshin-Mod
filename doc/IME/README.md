# IME 控制（Windows）

Minecraft 1.12.2 在游戏内需要关掉输入法，否则 WASD、快捷栏等按键会被中文输入法的候选框吃掉；
打开聊天/告示牌时又需要能正常输入中文。实现位于
`src/main/java/com/vbuser/genshin/tool/ime/`，是纯 Java，没有任何 native 库。

## 旧实现的问题

以前由 `libs/ime.jar` + `ime_controller.dll/.so/.dylib` 完成，源码已丢失。反推它的行为：

1. 通过 `keybd_event(VK_CAPITAL)`（Linux 用 `XkbLockModifiers`，macOS 用 `CGEventPost`）**模拟 CapsLock**，
   依赖“CapsLock = 中英切换”这一输入法配置；副作用是会真的改变系统 CapsLock 状态，不同输入法下也不可靠。
2. 是 JNI 库：加载失败时会把 `.dll` 解压到 `java.home/bin`（JRE 安装目录），需要管理员权限、
   会被 JDK 升级/多 JVM 环境破坏，也很不干净。
3. 三个平台共用同一套“按键模拟”思路，macOS/Linux 的所谓实现只是切 CapsLock 指示灯，
   并不能真正切换 fcitx/ibus 或 macOS 输入源。

## 新实现

纯 Java，复用 mod 里已经内嵌的 `libs/jna-5.14.0.jar`（原本给 Media Foundation 解码用），
直接调用 IMM32：

```text
进入世界（player != null && currentScreen == null）
    hwnd = 按进程号 + 窗口类名 "LWJGL" 找到游戏窗口
    saved = ImmAssociateContext(hwnd, NULL)      // 把 IME 上下文摘下来
打开任意 GUI（聊天/告示牌/搜索……）
    ImmAssociateContext(hwnd, saved)             // 原样挂回去
```

- 窗口没有 IME 上下文时，按键直接进游戏，不会产生预编辑/候选窗。
- 挂回去的是**原来那个上下文**，所以用户的中英模式、转换状态都保留。
- 不模拟任何按键，不修改 CapsLock，不写任何系统目录。
- 游戏中如果真的切了输入法（Ctrl+Shift / Win+Space），系统可能重新关联上下文；
  每 tick 会复查一次，发现被重新关联就再摘掉。
- 全屏切换时 LWJGL 会重建窗口：tick 里发现旧 HWND 失效就按窗口类名重新找、重新摘除。
- 如果 JNA/imm32 加载失败（或非 Windows），只打一条 debug 日志并保持 no-op，不会让游戏崩溃。
- 只在客户端注册（`Main.init` 的 client 分支），专用服务器不会加载这些类。

## 文件

| 文件 | 作用 |
| --- | --- |
| `src/main/java/com/vbuser/genshin/tool/ime/ImeNative.java` | 手写的 JNA 绑定（user32 / imm32 / kernel32），只有需要的几个函数 |
| `src/main/java/com/vbuser/genshin/tool/ime/ImeController.java` | 窗口定位 + 上下文挂起/恢复状态机 |
| `src/main/java/com/vbuser/genshin/tool/ime/IMEHandler.java` | Forge 客户端 tick 胶水 |
| `tools/ime-probe/IMEProbe.java` | 可选的自测程序：不启动游戏也能验证 IMM32 序列 |
| `tools/ime-probe/ControllerProbe.java` | 可选的自测程序：直接驱动真实的 `ImeController` 状态机 |

## 构建

实现就是普通的 mod 源码，不需要额外的源目录、预编译 jar 或 native 库；
`gradlew build` 会像其他 `com.vbuser.genshin.*` 代码一样把它编进去。
原来的 `libs/ime.jar` 已删除（需要找回旧实现时仍在 git 历史里）。

## 平台

目前只实现 Windows（IMM32）。Linux/macOS 上为 no-op：

- 旧的 macOS/Linux 代码只是切换 CapsLock 指示灯，并没有真正关掉输入法，因此不算功能回退；
- 真要支持，需要分别对接 XIM（fcitx/ibus）和 macOS 的 TIS，属于另一套实现，不在本次范围内。

## 验证

本机（Windows + 搜狗 TSF 输入法）用 `tools/ime-probe/ControllerProbe.java` 直接驱动真实的
`ImeController`（开一个临时 LWJGL 窗口，不启动 Minecraft）：

```text
hwnd = native@0x8094a
context before suppress = native@0xa7097b
context after suppress  = null
context after suppress#2= null
context after restore   = native@0xa7097b
context after restore#2 = native@0xa7097b
```

说明：能找到 `LWJGL` 窗口；`suppress()` 后上下文确实为空；重复调用保持幂等；
`restore()` 拿回的是原来那个上下文，重复调用也不会破坏状态。

游戏内预期行为：主界面/游戏中按键不再触发候选窗；打开聊天或告示牌可正常输入中文；
Alt+Enter 切换全屏后仍然生效。

两个自测程序的编译运行方式见各自文件顶部注释（需要 lwjgl 2.9.4 的 jar 与 natives）。
