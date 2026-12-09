# FakeLoc × Route Lab 轨迹桥修复版

基于 FakeLoc v1.17.3（上游 `14638e66`，MIT）。当前版本 `1.17.3-routefix` / versionCode 31，配套 Route Lab 1.0.8+。

## 这次真正修复的问题

先前桥接版以 `lastFailureAt = Long.MIN_VALUE` 初始化退避状态，然后用 `now - lastFailureAt < 10000` 判断是否跳过读取。JVM Long 减法溢出为负数，导致首次读取永远被跳过：开关已开也根本不会查询 Provider，随后调用方仍输出锚点与随机漂移。这个错误在已交付的 Provider 版与未交付的早期 TCP 版都存在。

旧版根因可以通过 `BridgeBackoffRepro.java` 输出 `firstFetchBlocked=true` 复现；新行为测试直接编译生产 `RouteBridge.kt`，覆盖真实初始化与 `current()` 调用，不能用编译成功代替运行验证。

**纠正旧诊断**：QQ targetSdk=34 加上 shell 能查询 Provider，不能证明 QQ 的查询被包可见性过滤。目标进程的查询成功/报错尚未获取；不要再把包可见性说成已确诊，也不要未经核验就补坐标偏移。

## 改动

- `RouteBridge.current()` 只读有效缓存，并安排单个 daemon 工作线程刷新；不在 App 的读取线程做 Binder/TCP IO。
- 改为绝对截止时间，冷启动立即安排读取；刷新节流 400ms，失败重试 1s。
- 优先读取 `content://dev.dsh.routelab.route/position`，因此保留 Route Lab **1.0.8** 兼容；只有失败才尝试 Route Lab 1.0.9 的可选 `127.0.0.1:21819` 通道。
- 源时间戳超过 3s、未来时间、停止状态、协议或坐标无效均拒绝；错误会清掉旧坐标，禁止无限冻结在上一个点。
- 开关变化使缓存及在途结果失效，防止旧会话回填。
- 平台 Location 与腾讯 SDK 的速度 Getter 同步跟随轨迹，避免坐标已动但仍报锚点速度。日志记录 `acquired via provider/tcp` 或 `anchor fallback active`。

## 构建与签名

`python3 tests/route-bridge/run-tests.py` 后执行 `./gradlew assembleRelease`。工作流先跑真实桥行为回归，再构建整包。

两轮旧 CI 自动生成的 debug 证书实测不同（旧已交付版 `17dbcde7…92d765c`，早期 TCP 版 `96933ebe…481ac7`），不能声称可覆盖升级。修复版在交付前使用本地持久密钥重签，私钥不进仓库或交付包；证书以最终验签报告为准。包名仍是 `io.github.cobylinweiqi.fakeloc`，不是换包名。

**本次新证书与用户已装旧桥不同：不能直接覆盖。卸载会清空 FakeLoc 本地配置，操作前应先导出或记录设置；用户自行决定是否卸载重装。Minis 不自动安装/卸载。后续修复版必须复用同一个持久签名。**

## 使用及验证

1. Route Lab 可先保留 1.0.8，无需为了此次已复现错误先升级 1.0.9。
2. FakeLoc 的轨迹来源开关保持打开；LSPosed 目标作用域保持不变，不勾 Route Lab 自身。替换模块后需重新启动目标进程。
3. 验收以路线开始后目标进程日志出现 `Route Lab track acquired via provider/tcp`、连续坐标匹配 Route Lab 以及实际画出所规划路线为准。里程增加或蓝点出现都不能单独证明桥已通。

## 已验证与未验证

- 生产 core+xposed 全套：kotlinc 2.1.20 + 官方 API35 + libxposed API101 编译通过，只有上游既有 Consumer 转换警告。
- 真实 `RouteBridge.kt` 的 25/25 JVM 行为场景通过：首次读取、0时钟、单worker并发、400ms节流、1s退避、3s过期、停止/异常清缓存、代际失效、自身豁免、无上下文、非法数据、Provider优先、真实TCP兜底/非法JSON。细目见 `tests/route-bridge/README.md`。
- JVM doubles 不验证 Android Binder/包可见性/真实 LSPosed 注入；速度Hook目前是编译验证，未宣称真机通过。最终 Gradle 构建、产物完整性和签名以交付报告为准。
- 真机端到端尚未完成。`test/reference_values.txt` 未找到，无法对照参考值，不应写作“与参考值一致”。
