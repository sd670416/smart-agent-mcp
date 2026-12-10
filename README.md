# WorkBuddy 工程管理智能体接入

## 启动

1. 使用包含 WorkBuddy 外部接口的 smart-boot 版本，设置 `SMART_AI_WORKBUDDY_ENABLED=true`。保持 AI 查询权限控制开启。启动 smart-boot 和包含结构化结果事件的 smart-agent。
2. 在本目录用 Java 21 执行 `mvn -o -q package`，然后按实际环境设置以下变量并启动网关。

```powershell
$env:WORKBUDDY_BUSINESS_ENABLED = 'true'
$env:WORKBUDDY_SMART_AI_BASE_URL = 'http://127.0.0.1:8888'
$env:WORKBUDDY_TASK_DIRECTORY = 'F:/project/gongcheng/mcp/workbuddy-tasks'
java -jar target/smart-agent-mcp-0.1.0-SNAPSHOT.jar
```

默认监听本机 18081。WorkBuddy 在同一台机器运行时，配置 Streamable HTTP 地址 `http://127.0.0.1:18081/mcp`。业务调用需要客户端在每次 HTTP 请求中提供普通账号的 `Authorization: Bearer <token>`、`Tenant-Id` 和 `Identity-Id`。凭证通过客户端连接配置传输。任务目录保存业务结果，目录访问仅授予网关运行账号。每个目录供一个网关实例使用。

## 调用规则

| 工具 | 参数 | 用法 |
| --- | --- | --- |
| `engineering_agent_capabilities` | 无 | 检查工具发现及网关业务开关 |
| `engineering_agent_chat` | `question`、`requestId`、可选 `conversationId` | 首问省略会话编号，追问复用上次返回的编号 |
| `engineering_agent_status` | `taskId` | 查询任务状态与结果 |
| `engineering_agent_confirm` | `conversationId`、`clarificationId`、`optionId`、`requestId` | 展示选项，等用户明确选择后提交 |
| `engineering_agent_cancel` | `taskId` | 取消排队任务或请求停止运行任务 |

问答和确认返回任务编号。对 `QUEUED`、`RUNNING` 或 `CANCEL_REQUESTED` 按 2–3 秒间隔查询状态。每次新操作使用新的请求编号，网络重试保留原编号和原参数。执行结果中的 `reply.conversationId` 用于追问，`reply.result.answer` 用于回答，`reply.result.datasets` 用于表格和报表。多张表分别使用各自分页信息。收到 `WAITING_CONFIRMATION` 时读取 `reply.result.clarification`。

结果保留 15 分钟，状态查询使用提交任务时的同一授权凭证。重启后已完成结果可在保留期内查询，未结束任务显示 `STREAM_INTERRUPTED`。运行中取消若仅观察到断流，应报告连接中断。

## 联调验收

1. 在 WorkBuddy 调用能力查询，确认能发现业务工具。
2. 用同一普通账号分别在 WorkBuddy 和本地智能助手查询可见项目，核对范围、总数和分页。WorkBuddy 追问“查看第一条的项目详情”，确认会话延续。
3. 触发一次重名澄清，按用户选择的选项继续，核对返回的数据。
4. 重发相同请求编号和参数，确认任务编号一致。复用编号提交不同内容，确认被拒绝。
5. 取消一个未完成任务，查询最终状态。随后用另一账号查询原任务，确认被拒绝。
6. 在保留期内重启网关，确认原凭证仍可读取已完成任务，未完成任务显示中断。

WorkBuddy 客户端传输与请求头支持，以及真实账号的端到端行为，均待实测。
