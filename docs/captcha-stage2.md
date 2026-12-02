# 下次验证自动留痕（第二批）

## 已接入的行为

- 不需要提前提供截图。运行修改后的程序后，`completeCaptcha` 调用自动创建持久记录。
- Token 服务进入新的待验证状态时，即使没有验证 URL，也保存 `VERIFICATION_REQUIRED` 记录。
- hasLogin 发现风控时记录元数据；没有验证页地址时没有组件截图。
- 页面加载后，在总时间预算内等待组件出现；最多观察 12 次、组件等待最多 3 秒。
- 只截图已知组件：NC 滑轨、Geetest 图像区、Yidun 背景图。跨 iframe 搜索最多 8 个 frame，每种选择器最多检查两个元素。
- 未识别组件只记 frame 数、候选组件数和 `NOT_FOUND`，不保存页面正文、DOM、完整页面截图或原始 URL。
- 截图区最大 1200×800 CSS 像素，文件最大 1 MiB；包含可编辑表单的区域不截图。
- 无头且无远程桌面时执行短时观察，浏览器导航及组件等待共用最多 10 秒预算；随后结束，不写回浏览器配置或凭证。
- 浏览器启动失败、没有 Cookie、容量不足、开关关闭等仍保留对应结果；截图并非每次都有。
- 浏览器创建本身受现有 PlaywrightManager 的启动实现约束，不能将上述预算解读为整个方法的硬性执行时限。

## 默认配置与存放位置

```dotenv
CAPTCHA_EVIDENCE_ENABLED=true
CAPTCHA_EVIDENCE_DIR=./data/captcha-evidence
CAPTCHA_EVIDENCE_MAX_RECORDS=100
```

Windows 从 `D:\codex1\YuZhanggui-work` 启动时，默认目录为
`D:\codex1\YuZhanggui-work\data\captcha-evidence`。
Docker 默认工作目录下为 `/app/data/captcha-evidence`，使用现有 app-data 卷持久化。
自定义目录时应自行保证挂载和写入权限。

每次调用使用独立 UUID。`UUID.json` 包含：时间戳、内部账号编号、阶段、结束结果、耗时、
观察次数、组件类型、截图结果和可选 `UUID.png` 文件名。
记录先写临时文件再替换；最近 100 条记录及关联截图自动保留，重启后仍能读取。
结果为 null 表示没有正常结束，例如进程中途退出，不代表验证成功。
并发调用、新的待验证状态会生成不同记录，条数不是独立真实验证会话数。
采集或写盘失败不改变原验证结果；存储故障计数可查询。

```http
GET /api/websocket/captcha/history
Authorization: Bearer <TOKEN>
```

接口沿用已有登录认证，只返回记录；图片留在数据目录，不增加公开静态文件服务。
`diagnostics` 仍是进程内统计，`history` 从磁盘读取最近记录。重启清空的是前者，不是后者。
新增的记录不保存 Cookie、Token、密码、URL 查询参数或异常正文。现有其他模块日志不包含在这项约定中。

## 运行与验证

```powershell
Set-Location D:\codex1\YuZhanggui-work
.\mvnw.cmd -B -ntp '-Dcaptcha.browser.tests=true' test
.\mvnw.cmd -B -ntp -DskipTests package
```

浏览器测试只使用本地 HTML、虚构账号编号和内存页面，不访问平台。
测试默认不下载浏览器；Windows 使用已安装 Chrome/Edge，其他环境可以指定
`-Dcaptcha.browser.executable=/absolute/path/to/chrome`，或使用已安装的 Playwright Chromium。
不启用 `captcha.browser.tests` 时，五项浏览器测试跳过，其余测试正常运行。

本批不是自动拖动功能，也没有真实 90% 通过率证据。截图成功、凭证采集和连接恢复是不同状态。
本地代码与构建不等于已部署；部署并保持服务运行后，下一次进入上述分支才会自动留痕。
验证已经处于暂停状态的账号不会因升级而自动重放旧请求。
共享 Playwright 运行时跨线程隔离仍是已有待处理事项。

## 后续分析用提示词

```text
请分析 data/captcha-evidence 中最近一次完整记录及其关联组件截图。
先核对 outcome、stage、observationAttempts 和 observation.status；
区分无组件、截图失败、凭证采集及连接恢复，不把截图当作验证通过。
只依据已有记录提出可测试的修改，不推算真实通过率，不要求提供 Cookie 或密码。
```
