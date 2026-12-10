---
name: engineering-assistant
description: 用户要查询、统计或比较工程系统中的项目、合同、审批待办或其他实时业务数据，或继续追问工程助手刚返回的结果时，调用工程助手 MCP。用户明确说“用工程助手查”时也适用。通用工程知识和写作任务可直接回答。
---

# 工程助手

1. 调用已启用的工程助手 MCP 工具 `engineering_agent_chat`，传入用户的业务问题 `question` 和本次操作唯一的 `requestId`。首次查询省略 `conversationId`。同一业务会话的追问沿用最近一次返回的 `reply.conversationId`，把追问交给工具实时查询。网络重试沿用同一请求编号和参数。
2. 拿到 `taskId` 后调用 `engineering_agent_status`。任务处于 `QUEUED`、`RUNNING` 或 `CANCEL_REQUESTED` 时，每隔约 2 至 3 秒继续查询状态。等待达到客户端时限时，告知用户任务状态。用户明确要求取消时，调用 `engineering_agent_cancel`。
3. 收到 `WAITING_CONFIRMATION` 时，向用户展示 `reply.result.clarification` 中的选项并等其选择。用 `engineering_agent_confirm` 提交对应的 `conversationId`、`clarificationId`、`optionId` 和新的 `requestId`，再查询新任务状态。
4. 查询完成后，按 `reply.result.answer` 和 `reply.result.datasets` 返回业务结果。依据各数据集的分页信息说明已展示范围。保留业务字段名称、金额精度和统计口径。查询失败时转述可操作的提示，避免猜测结果。
5. 工具不可用时，请用户在 WorkBuddy 的 MCP 服务管理里检查工程助手连接。需要认证时，请用户点对应连接的「连接」并在浏览器完成工程系统授权。令牌由客户端管理。
