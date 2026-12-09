# FakeLoc × Route Lab 轨迹桥（本地补丁）

基于 FakeLoc v1.17.3（上游 commit `14638e66`，MIT）。本补丁给 FakeLoc 增加"跟随轨迹模拟器（Route Lab）"通道：Route Lab 1.0.8+ 在本机运行定点/路线模拟时，FakeLoc 作用域内的 App 收到的是轨迹的当前坐标、配速与航向，而不是静态锚点。模拟停止或 Route Lab 不在线时自动回退锚点，不影响既有用法。

## 改动清单（相对上游 1.17.3）

| 文件 | 改动 |
|---|---|
| `xposed/RouteBridge.kt` | 新增。读取 `content://dev.dsh.routelab.route/position`（协议 `route-lab-1`），400ms 缓存节流、3s 过期判定、失败 10s 退避；行契约不符一律回退锚点 |
| `xposed/HookState.kt` | `position()` 优先消费轨迹；`applyTo()` 输出轨迹自身的速度/航向；`selfCheck()` 增加 `routeBridge=` 字段 |
| `core/SpoofConfig.kt` | 新增 `routeBridge` 字段，默认 `false` |
| `core/ConfigCodec.kt` | 新增 `route_bridge` 键；旧配置无该键时解码为关（无迁移） |
| `ui/SettingsScreen.kt` | 设置页新增"轨迹来源"卡片与开关 |
| `res/values*/strings.xml` | en/zh 各 4 条新字符串 |
| 版本号 | 不变（1.17.3 / versionCode 30）。自编译包签名与官方不同，本就不能覆盖安装官方包，装前需卸载官方版 |

## 构建与启用

1. 逐个套用 `fakeloc-1.17.3-route-bridge.patch`（或在补丁根目录直接改源码），`./gradlew assembleRelease` 自编译。**包名/签名与官方 Release 不同：先卸载官方版再装自编译版。**
2. LSPosed 启用模块，作用域：目标 App + 默认的 `android` 与 `com.android.providers.settings`（反检测需要）。**不要把 `dev.dsh.routelab` 加进作用域**——Route Lab 必须看见自己的模拟输出，桥在其进程内也已显式禁用。
3. Route Lab 升级到 1.0.8+，启动定点或路线模拟。
4. FakeLoc 设置页 → 信号微调 → 轨迹来源 → 打开"跟随轨迹模拟器（Route Lab）"。新作用域/新配置的 App 需重启一次。

## 行为与边界

- 数据通道：FakeLoc 每 ≤400ms 拉一次 Route Lab 发布行；`running=0`、`updated_elapsed_millis` 超过 3 秒、协议不符、坐标为空 → 一律回退锚点并在 LSPosed 日志记录（tag `RouteBridge`）。
- 速度/航向：轨迹自带配速与航向（`useSpeed` 开启时生效；航向始终随轨迹）。
- 反检测：Route Lab 刻意保留系统 mock 标记；FakeLoc 的 antiMock 开关会照常抹掉它——两者组合后是否开启由你在设置页决定。
- `system` 作用域：若你启用了系统级 hook（GMS 融合修正），桥开启时全机都被改写为轨迹——这是上游既有的系统级语义，与本补丁无关。
- GPS 坐标系：Route Lab 输出 WGS-84；地图 SDK 通道（GCJ-02）沿用 FakeLoc 既有换算。

## 验证状态（诚实边界）

- 真编译通过：core + xposed 全套（含新增 RouteBridge）用 kotlinc 2.1.20 + 官方 android-35 平台 + libxposed api-101.0.0 AAR 编译零错误（唯一 warning 为上游既有未检查转换）。
- 运行验证：ConfigCodec 往返 8 项断言通过（含旧 blob 兼容、垃圾输入回退）。
- **未验证**：SettingsScreen.kt（Compose 需 AGP/Compose 插件，沙箱无法编译）、整包 Gradle 构建、真机端到端（LSPosed 注入 → 桥拉取 → 目标 App 显示）。这些需在你本机按上述步骤构建后验收。
- Route Lab 侧（发布端）已全量回归：13,841 项断言通过，见 route-lab/upgrades/1.0.8/。
