# Opensky Android MVP

基于 [`saadkamal/opensky`](https://github.com/saadkamal/opensky)（v0.9.7）分层低延迟架构实现的 Android 原生原型。

## 已实现核心能力

1. **纯 Kotlin 核心模块（`:core`，100% 单元测试覆盖）**：
   - `LocalCommandRouter`：中英文内置短语短路（0 截屏、0 模型调用），支持 15 秒滚动方向记忆（`向下滚动` → `再滚动一点`）、编号点击（`点击编号十二` / `click 2`）、打开应用、系统导航。
   - `ControlNormalizer`：复刻 `app/controls/map.js` 的白名单角色过滤、`cleanName()` 隐私脱敏（过滤 `sk-`、OTP、6 位验证码、邮箱、URL）、`[0, 1000]` 归一化坐标和防 Prompt 注入头。
   - `RiskClassifier`：复刻 `app/controls/cost.js` 的 7 级风险分类（`pay`/`delete`/`run`/`send`/`record`/`move`/`agree`）与中英文正则拦截。
   - `WorkflowEngine`：复刻 `app/workflows.js` 的多步本地工作流编译与 `{{field}}` 参数绑定。
   - `SessionGuard`：单调递增 `AtomicLong` 会话计数器（防取消竞态）、帧哈希去重与 4 轮纯文本追问缓存。
2. **Android 端原生驱动与界面（`:app`）**：
   - `OpenskyAccessibilityService`：按需抓取无障碍树（跳过密码框）、控件直触点击（`ACTION_CLICK`）、`dispatchGesture` 模拟点击/滑动/长按、动态 `PackageManager` 应用启动、Android 11+ `takeScreenshot()` 与 `FLAG_SECURE` 黑屏检测。
   - `OverlayService`：可拖动透明悬浮输入条、48 控件编号徽章层、视觉标注层、35 ms 防遮挡自动隐藏与高风险操作确认卡片（24 秒自动取消）。
   - `VoiceInputManager`：基于系统流式 `SpeechRecognizer` 的抢跑本地指令短路。
   - `VisionAiClient`：OpenAI 兼容 Vision + Function Calling 接入（支持 Ollama / OpenAI / OpenRouter 等）。

## 构建方式

```bash
./gradlew :core:test :app:assembleDebug
```
