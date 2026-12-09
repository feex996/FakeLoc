# RouteBridge 设备外 JVM 行为回归

本目录只提供测试：直接编译 `app/src/main/java/io/github/cobylinweiqi/fakeloc/xposed/RouteBridge.kt`，没有拷贝/改写桥逻辑，也不编译真实 Android/LSPosed 依赖。每个用例启动独立 JVM，保留真实对象首次初始化行为，避免用反射改写生产私有状态。

## 调用

```sh
cd /var/minis/workspace/fakeloc-audit/fakeloc-bridge
python3 tests/route-bridge/run-tests.py
# 不占用实际 TCP 21819 的核心回归（22 项）
python3 tests/route-bridge/run-tests.py --no-tcp
# 列出用例 / 挑选回归
python3 tests/route-bridge/run-tests.py --list
python3 tests/route-bridge/run-tests.py first-fetch async-single-flight invalidate-inflight
```

脚本打印完整 `kotlinc` 和每条 `java` 命令；编译/任一用例失败返回非零。产物、编译日志、各用例日志及 `results.txt` 在 `.build/`（已忽略）。测试记录生产 SHA256，并在编译期间源文件变化时拒绝给出混合快照结果。

工具默认：

- Java 11 `/usr/lib/jvm/java-11-openjdk`；实际默认 `/usr/bin/java` 在当前沙箱指向不能启动的 JDK，因此脚本显式选择已验证的 Java 11。
- kotlinc `/var/minis/workspace/route-lab-integration/.tools/kotlinc/bin/kotlinc`（2.1.20）。
- 真实 org.json `/var/minis/workspace/route-lab-integration/.tools/json-20240303.jar`。
- 可覆盖 `ROUTE_TEST_JAVA_HOME` / `ROUTE_TEST_KOTLINC` / `ROUTE_TEST_JSON_JAR`。当前网络审计依赖 Java 11 SecurityManager，不能直接以已移除该 API 的新 JDK 代替。

真实编译形态（所有参数均由运行脚本展开成绝对路径打印）：

```sh
JAVA_HOME=/usr/lib/jvm/java-11-openjdk \
  /var/minis/workspace/route-lab-integration/.tools/kotlinc/bin/kotlinc \
  -jvm-target 11 \
  -classpath /var/minis/workspace/route-lab-integration/.tools/json-20240303.jar \
  -include-runtime -d tests/route-bridge/.build/route-bridge-tests.jar \
  tests/route-bridge/stubs/*.kt tests/route-bridge/*.kt \
  app/src/main/java/io/github/cobylinweiqi/fakeloc/xposed/RouteBridge.kt
```

## 夹具与断言边界

- `stubs/` 仅实现 Context/ContentResolver、Cursor、Uri、可控 SystemClock、可反射调用的 ActivityThread，以及记录日志的 HookState/HookKit。
- Provider 可控制行/null/异常/闸门延迟，并记录查询 URI、线程、daemon、并发峰值和游标关闭次数；从不调用 Binder。
- Java 11 网络探针记录 socket connect 线程；除三个真实 TCP 用例外模拟 TCP 不可用，防止测试错误消费设备已有镜像。
- 三个 TCP 用例使用真实 `127.0.0.1:21819` 和真实 org.json。端口必须空闲，不可与运行中的 Route Lab 镜像同时执行；占用应报告失败，或明确选 `--no-tcp`，不静默跳过。
- 协议时间全由可控单调时钟推进，不 `Thread.sleep` 等 400/1000/3000ms；线程交接使用 CountDownLatch、1ms 短轮询和少量 30ms 短暂调度等待。每个 JVM 上限 8s，延迟 Provider 闸门上限 3s。
- getter 的时延门限为 100ms（不是精密性能基准），并结合查询线程/daemon 断言验证不在调用线程 IO。
- 本套不是 Android Binder、包可见性、SELinux、真实主线程 Looper、HookState 消费链、LSPosed 或端到端设备验收；没有操作手机、没有推远端、没有修改生产代码。

## 用例清单及最近结果

生产 SHA256：`7d7e4a1c9be9c73d2272b48cd3bdd35170f036b5a7f75b8522129c2e6b0a75be`。

最近完整执行：**25/25 PASS，脚本退出 0**。

| 用例 | 验证 | 结果 |
|---|---|---|
| first-fetch | 真冷启动即安排 provider；返回先 null 后有效纬经度/速度/航向/runId；游标关闭、日志记录 | PASS |
| zero-clock-first-fetch | 单调时间为 0 也安排首次 fetch，不受 Long.MIN_VALUE 差值溢出阻断 | PASS |
| async-single-flight | 阻塞 Provider 时 getter 不等待；32×100 并发读取最多一个 fetch；同 daemon worker IO | PASS |
| cache-throttle | 399ms 不刷新；400ms 刷新；高频缓存读取不额外查询 | PASS |
| missing-backoff | 缺失后 999ms 不重试；1000ms 重试并可恢复 | PASS |
| expired-cache | 3001ms 缓存失效，即使新 fetch 阻塞也绝不返旧点 | PASS |
| source-age | 按源 updated 而非抓取时间计龄；2999/3000ms 有效，3001ms 无效 | PASS |
| stop-clears-cache | running=0 后刷新清空；长期不保留旧点 | PASS |
| error-clears-cache | Provider 异常且 TCP 不可用时清空；长期不保留旧点 | PASS |
| invalidate-inflight | 双闸门保证旧代结果不可短暂复活；新代可恢复；不产生并行 worker | PASS |
| self-exemption | dev.dsh.routelab 既不查 Provider 也不连 TCP | PASS |
| missing-context | currentApplication=null 安全返回；invalidate 后上下文恢复可抓取 | PASS |
| reject-future | updated=now+1 拒绝 | PASS |
| reject-stale | updated=now-3001 拒绝 | PASS |
| reject-zero-time | updated=0 拒绝 | PASS |
| reject-protocol | 协议不符拒绝 | PASS |
| reject-stopped | 首次 running=0 拒绝 | PASS |
| reject-nan-lat | NaN 纬度拒绝 | PASS |
| reject-infinite-lon | Infinity 经度拒绝 | PASS |
| reject-nonnumeric-lat | 非数值纬度拒绝 | PASS |
| reject-null-lat | null 纬度拒绝 | PASS |
| reject-missing-lon | 缺失经度列拒绝且游标关闭 | PASS |
| provider-priority | Provider 与真实 TCP 同时有效时 Provider 胜出，不尝试 TCP | PASS |
| tcp-fallback | Provider 缺失后真实 TCP JSON 兜底，IO 在 daemon worker | PASS |
| tcp-malformed | TCP 非法 JSON 安全拒绝 | PASS |

`reference_values.txt`：已在 `/var/minis/`（含 mounts）搜索，未找到，**未对照**。测试常量来自任务协议与受测 API，不声称已对照外部黄金数据。
