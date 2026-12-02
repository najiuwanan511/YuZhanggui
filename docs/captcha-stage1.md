# 滑块自动化：第一批基础改造

## 本批实现

1. 保留 v1.0.8 作为基线，不直接恢复已撤回的识别器。
2. 验证请求按账号合并；并发容量、关闭页面、中断和异常均有明确结果。
3. 导航和 Cookie 轮询共用单调时钟预算，避免各自再等待一个完整超时。
   浏览器启动仍受 PlaywrightManager 原有启动超时约束，不是强制取消任务的总超时。
4. 轮询间隔使用 Playwright 事件等待，处理浏览器事件，不使用 Thread.sleep 阻塞事件派发。
5. 回收的 Cookie 通过账号、记录 ID、原始 Cookie 内容进行比较后更新；更新零行不算成功。
6. 新凭证清除旧 Token 缓存，但仅收到 x5sec 不把 Cookie 状态强行标记为验证通过。
7. 浏览器配置保存使用同一账号凭证更新锁，旧会话不再保存到已更新的本地凭证快照。
8. 验证状态接口读取真实连接与待验证状态，不再始终返回 connected=false，也不主动重放旧凭证。
9. 新增脱敏阶段诊断与认证保护下的查询接口。
10. 获取 Token 后重新读取最新 Cookie，避免新 Token 配旧 x5sec；凭证所属账号变化时停止连接。

## 诊断接口

`GET /api/websocket/captcha/diagnostics`

沿用现有 API 登录认证。返回数据包括：

- totalRequests：本进程收到的 completeCaptcha 调用总数，包含禁用、无头模式跳过及重复请求。
- inProgress：正在处理的调用数。
- windowCapacity：最近结果上限，固定为 100。
- outcomeCounts：本进程累计结果计数，枚举集合大小固定。
- recentAttempts：最近 100 个已结束调用，按结束顺序排列。

每条结果仅包含 attemptId、accountId、stage、outcome、durationMs。
结果不接收 URL、Cookie、Token、响应正文、截图或异常消息；现有项目其他日志不在此承诺内。
进程重启后内存统计重新开始；结构化日志使用项目已有日志配置。

主要结果：

| outcome | 含义 |
| --- | --- |
| CREDENTIAL_CAPTURED | 新凭证已写回；尚不代表平台接受或连接恢复 |
| SUPERSEDED | 凭证快照已变化、被删除或条件更新未命中 |
| TIMED_OUT | 本次等待预算耗尽 |
| PAGE_CLOSED | 验证页已关闭 |
| ACCOUNT_BUSY | 同账号已有验证调用 |
| CAPACITY_EXCEEDED | 浏览器验证容量已满 |
| NO_COOKIE | 没有可用的持久化凭证记录 |
| INVALID_REQUEST | 账号或验证地址未满足输入要求 |
| DISABLED / HEADLESS_WITHOUT_REMOTE | 当前配置不执行浏览器人工验证 |
| INTERRUPTED / ERROR | 任务中断或执行异常 |

## 连接状态

`POST /api/websocket/captcha/verification/complete`

- 仅当无待验证状态且实际消息连接在线时，返回 code=200、connected=true。
- 仍有待验证状态或连接尚未恢复时，返回 code=1001、connected=false。
- 查询本身不清除验证状态，不获取 Token，不启动连接。

## 测试

运行项目 Maven Wrapper 的 test 目标。测试包含浏览器服务的 mock 回归、
并发重复调用、单一时间预算、异常释放、真实 H2 数据库条件更新，以及连接状态读取。
测试全部使用本地虚构凭证；不会访问平台账户或触发真实验证码。

## 后续实现与验收

本批保留现有人工验证入口，尚未新增滑块识别和自动拖动，也没有实测通过率。
下一批需要验证组件样本与脱敏失败日志，才能确定组件定位、识别与拖动适配。
共享 Playwright 运行时的跨账号/跨业务线程隔离也需要单独验证。

最终通过率以连续 100 个真实验证会话为最小验收窗口：

1. 分母包含所有触发会话，不排除不支持类型、超时与人工介入。
2. 每个会话最多三次自动尝试，重试不增加会话分母。
3. 分别报告首次通过率与三次内完成率。
4. 平台接受验证、凭证保存且连接恢复后才算全自动成功。
5. 至少 90 个会话满足上述全部条件，才达到该窗口的 90% 目标。
6. 浏览器诊断请求数不等于验证会话数，CREDENTIAL_CAPTURED 数不等于成功数。

基线和本地回归结果是工程质量证据，不是验证码真实通过率证据。
