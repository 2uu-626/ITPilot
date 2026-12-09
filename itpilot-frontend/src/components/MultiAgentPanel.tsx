import { Alert, Button, Space, Tag } from 'antd';
import type { AgentState, AgentTrace, ContextTrace, ToolCall, Usage } from '../services/ai';

export const modeLabels: Record<string, string> = {
  AUTO: '自动模式（智能路由）',
  DIRECT_CHAT: '直接对话',
  KNOWLEDGE_RAG: '知识库RAG问答',
  SINGLE_AGENT: '单智能体',
  MULTI_AGENT: '多智能体协同',
  FIXED_WORKFLOW: '固定工作流',
};

const agentNames: Record<string, string> = {
  supervisor: '主管智能体 (Supervisor)',
  knowledge_agent: '知识库专家',
  diagnostic_agent: '故障诊断专家',
  ticket_agent: '工单管理专家',
  synthesize: '主管汇总',
  wait_user_input: '等待补充信息',
  fixed_workflow: '固定工作流',
  task_router: '智能任务路由器',
  model_router: '模型治理路由器',
  direct_chat: '直接问答',
  knowledge_rag: 'RAG知识库',
  single_agent: '单智能体',
};

const agentStates: Record<AgentState, [string, string]> = {
  RUNNING: ['执行中', 'blue'],
  WAITING_USER_INPUT: ['等待补充信息', 'gold'],
  WAITING_APPROVAL: ['等待人工确认', 'gold'],
  COMPLETED: ['任务完成', 'green'],
  FAILED: ['任务失败', 'red'],
  CANCELLED: ['任务已取消', 'default'],
};

const failureLabels: Record<string, string> = {
  MODEL_CONNECT_TIMEOUT: '连接模型超时',
  MODEL_STREAM_TIMEOUT: '模型流式响应超时',
  MODEL_RATE_LIMITED: '模型限流(429)',
  MODEL_SERVICE_ERROR: '模型服务异常(5xx)',
  MODEL_CIRCUIT_OPEN: '模型熔断保护',
  MODEL_UNAVAILABLE: '模型服务不可用',
  MCP_CONNECT_TIMEOUT: 'MCP连接或握手超时',
  MCP_CALL_TIMEOUT: 'MCP工具调用超时',
  MCP_UNAVAILABLE: 'MCP服务不可用',
  TOOL_EXECUTION_TIMEOUT: '单工具执行超时',
  TASK_TIMEOUT: '整体任务超时',
  AGENT_LOOP_DETECTED: '智能体重复调度',
  MAX_DISPATCHES_EXCEEDED: '超出最大调度次数',
  MAX_ROUNDS_EXCEEDED: '超出最大执行轮次',
  TOOL_PERMISSION_DENIED: '工具权限受限',
  CANCELLED: '任务已取消',
  UNKNOWN: '执行异常',
};

export const toolDisplayNames: Record<string, string> = {
  mcp__get_device_info: '查询设备',
  mcp__list_user_devices: '查询用户设备',
  mcp__check_network_status: '查询办公网状态',
  mcp__check_vpn_status: '查询VPN状态',
  mcp__check_dns_status: '查询DNS状态',
  mcp__search_fault_history: '查询历史故障',
  mcp__get_service_status: '查询IT服务状态',
  search_knowledge: '检索IT知识库',
  create_ticket: '创建工单',
  update_ticket: '修改工单状态',
  get_ticket: '查询工单',
  list_tickets: '查询工单列表',
  request_user_input: '请求补充信息',
};

const stepKindLabels: Record<string, string> = {
  ROUTER: '任务路由',
  MODEL: '模型容错',
  SUPERVISOR: '主管调度',
  AGENT: '专业执行',
  HANDOFF: '任务交接',
  TOOL: '工具调用',
  STATE: '状态变更',
};

export default function MultiAgentPanel({
  trace,
  tools,
  usage,
  contextTrace,
  locked,
  resume,
  cancel,
}: {
  trace: AgentTrace;
  tools: ToolCall[];
  usage: Usage | null;
  contextTrace?: ContextTrace;
  locked: boolean;
  resume: () => void;
  cancel: () => void;
}) {
  const { run, steps } = trace;
  const snap = run.stateSnapshot ?? null;
  const mode = run.executionMode ?? 'SINGLE_AGENT';
  const requestedMode = run.requestedMode ?? mode;
  const isMulti = mode === 'MULTI_AGENT' || mode === 'FIXED_WORKFLOW' || snap != null;
  const panelTitle = isMulti ? 'Multi-Agent协同执行'
    : mode === 'KNOWLEDGE_RAG' ? '知识库RAG执行过程'
      : mode === 'DIRECT_CHAT' ? '直接对话执行记录'
        : 'Single-Agent执行过程';
  const [label, color] = agentStates[run.state];
  const waiting = run.state === 'WAITING_APPROVAL' || run.state === 'WAITING_USER_INPUT';
  const approved = run.state === 'WAITING_APPROVAL' && run.approvalState === 'EXECUTED';
  const failureKind = run.failureKind ?? snap?.failureKind ?? null;
  const failureMsg = snap?.failureMessage ?? null;
  const currentAgentLabel = run.currentAgent ? (agentNames[run.currentAgent] ?? run.currentAgent) : null;
  const actualPrompt = contextTrace?.inputs?.reduce((acc, item) => acc + (item.providerPromptTokens ?? 0), 0) ?? 0;
  const estimatedInput = contextTrace?.inputs?.at(-1)?.estimatedInput ?? null;
  const retries = run.retryCount ?? 0;
  const circuitBreaks = run.circuitBreaks ?? 0;
  const fallbacks = run.fallbackCount ?? 0;

  return (
    <section className="chat-tool chat-agent multi-agent-panel" aria-label={isMulti ? 'Multi-Agent执行面板' : 'Agent执行记录'}>
      <div className="chat-tool-title">
        <Space wrap size={6}>
          <strong>{panelTitle}</strong>
          {requestedMode === 'AUTO' && <Tag color="purple">自动路由</Tag>}
          <Tag color={mode === 'MULTI_AGENT' ? 'geekblue' : mode === 'KNOWLEDGE_RAG' ? 'cyan' : 'default'}>
            {modeLabels[mode] ?? mode}
          </Tag>
          {run.usedModelName && (
            <Tag color="blue" title={run.usedModelId ?? undefined}>
              {run.usedModelName}{run.usedProvider ? ` (${run.usedProvider})` : ''}
            </Tag>
          )}
          {fallbacks > 0 && <Tag color="orange">已切换备用模型 ×{fallbacks}</Tag>}
          {currentAgentLabel && <Tag color="processing">当前：{currentAgentLabel}</Tag>}
        </Space>
        <Tag color={approved ? 'blue' : color}>{approved ? '已确认，等待继续' : label}</Tag>
      </div>

      <p className="muted" title={run.traceId ? `Trace ID: ${run.traceId}` : undefined}>
        {isMulti && <>调度 {run.dispatches ?? snap?.dispatchCount ?? 0}次 · </>}
        {(isMulti || mode === 'SINGLE_AGENT') && <>模型决策 {run.rounds}轮 · 工具调用 {run.calls}次 · </>}
        活跃耗时 {(run.elapsedMs / 1000).toFixed(1)}秒
        {run.firstTokenMs != null && <> · 首Token {run.firstTokenMs}ms</>}
        {usage?.totalTokens != null && <> · 实际Token {usage.totalTokens}</>}
        {actualPrompt === 0 && estimatedInput != null && <> · 估算输入 {estimatedInput}（未返回实际统计）</>}
        {(retries > 0 || circuitBreaks > 0 || fallbacks > 0) && (
          <> · 重试 {retries} · 熔断 {circuitBreaks} · 降级 {fallbacks}</>
        )}
        {run.traceId && <> · Trace {run.traceId.slice(0, 8)}</>}
      </p>

      {fallbacks > 0 && (
        <Alert
          type="warning"
          showIcon
          title={`当前请求触发模型容错降级（备用切换 ${fallbacks} 次）`}
          description={run.usedModelName ? `最终由可用模型 ${run.usedModelName} 完成响应。` : undefined}
        />
      )}

      {run.routeReason && (
        <div className="agent-summary-block">
          <Space wrap size={6}>
            <strong>任务路由依据</strong>
            {run.routeElapsedMs != null && <Tag>{run.routeElapsedMs}ms</Tag>}
          </Space>
          <p className="muted">{run.routeReason}</p>
        </div>
      )}

      {failureKind && failureKind !== 'CANCELLED' && (
        <Alert
          type="error"
          showIcon
          title={`失败类型：${failureLabels[failureKind] ?? failureKind}`}
          description={failureMsg ?? undefined}
        />
      )}

      {snap?.completedTasks && snap.completedTasks.length > 0 && (
        <div className="agent-flow" aria-label="Agent执行顺序">
          <Tag color="purple">Supervisor</Tag>
          {snap.completedTasks.map((task, idx) => (
            <span key={task.step + '-' + task.agentId + '-' + idx} className="agent-flow-node">
              <span className="muted" aria-hidden="true">→</span>
              <Tag color={task.status === 'COMPLETED' || task.status === 'EXECUTED' ? 'green' : task.status === 'WAITING_APPROVAL' ? 'gold' : 'blue'}>
                {task.step}. {task.agentName} ({(task.elapsedMs / 1000).toFixed(1)}s)
              </Tag>
            </span>
          ))}
        </div>
      )}

      {snap?.lastDecision && (
        <div className="agent-summary-block">
          <strong>公开调度摘要</strong>
          <p className="muted">
            意图：{snap.lastDecision.intent} · 复杂度：{snap.lastDecision.complexity} · 路由：{agentNames[snap.lastDecision.nextNode] ?? snap.lastDecision.nextNode}
          </p>
          <p>{snap.lastDecision.reason}</p>
        </div>
      )}

      {snap?.diagnosis && (
        <div className="agent-summary-block agent-diagnosis">
          <Space wrap size={6}>
            <strong>故障诊断结论</strong>
            <Tag color="cyan">模拟企业数据</Tag>
            {snap.diagnosis.needsHumanIntervention && <Tag color="orange">建议人工介入</Tag>}
          </Space>
          <p>{snap.diagnosis.summary}</p>
          {snap.diagnosis.checksPerformed.length > 0 && (
            <p className="muted">已执行检查：{snap.diagnosis.checksPerformed.join('、')}</p>
          )}
          {snap.diagnosis.evidence.length > 0 && (
            <ul className="agent-evidence-list">
              {snap.diagnosis.evidence.slice(0, 4).map((item, i) => <li key={i}>{item}</li>)}
            </ul>
          )}
          <p className="muted">{snap.diagnosis.simulatedDataNotice}</p>
        </div>
      )}

      {snap?.ragEvidence && snap.ragEvidence.citations.length > 0 && (
        <div className="agent-summary-block">
          <strong>知识库检索摘要</strong>
          <p className="muted">
            检索词：{snap.ragEvidence.queries.join(' | ')} · 排序：{snap.ragEvidence.ranking} · 命中 {snap.ragEvidence.citations.length} 条片段
          </p>
        </div>
      )}

      {(snap?.ticketInfo || snap?.approvalStatus) && (
        <div className="agent-summary-block">
          <Space wrap size={6}>
            <strong>工单与审批状态</strong>
            {snap.ticketInfo?.ticketNumber && <Tag color="blue">{snap.ticketInfo.ticketNumber}</Tag>}
            {snap.ticketInfo?.statusLabel && (
              <Tag color={snap.ticketInfo.status === 'PENDING' ? 'gold' : 'green'}>
                工单业务状态：{snap.ticketInfo.statusLabel}{snap.ticketInfo.status ? ` (${snap.ticketInfo.status})` : ''}
              </Tag>
            )}
            {snap.approvalStatus && (
              <Tag color={snap.approvalStatus.state === 'EXECUTED' ? 'green' : snap.approvalStatus.state === 'PENDING' ? 'gold' : 'default'}>
                审批状态：{snap.approvalStatus.label}
              </Tag>
            )}
          </Space>
          {snap.ticketInfo?.title && <p>{snap.ticketInfo.title}</p>}
        </div>
      )}

      {snap?.mcpResults && snap.mcpResults.length > 0 && (
        <details>
          <summary>MCP 诊断记录（{snap.mcpResults.length}条 · 模拟企业目录）</summary>
          <ol className="chat-agent-steps">
            {snap.mcpResults.map((mcp, i) => (
              <li key={i}>
                <strong>{toolDisplayNames[mcp.tool] ?? mcp.tool}</strong>{' '}
                <Tag color={mcp.state === 'EXECUTED' ? 'green' : 'red'}>{mcp.state}</Tag>
                {mcp.dataset && <Tag color="cyan">{mcp.dataset}</Tag>}
                {mcp.error && <span className="muted"> · {mcp.error}{mcp.failureKind ? ` (${failureLabels[mcp.failureKind] ?? mcp.failureKind})` : ''}</span>}
              </li>
            ))}
          </ol>
        </details>
      )}

      {snap?.handoffs && snap.handoffs.length > 0 && (
        <details>
          <summary>智能体任务交接记录（{snap.handoffs.length}次）</summary>
          <ol className="chat-agent-steps">
            {snap.handoffs.map((h, i) => (
              <li key={i}>
                <strong>{agentNames[h.fromAgent] ?? h.fromAgent} → {agentNames[h.toAgent] ?? h.toAgent}</strong>
                <div className="muted">目标：{h.goal}</div>
                {h.reason && <div className="muted">依据：{h.reason}</div>}
                <div>结果：{h.resultSummary} · {(h.elapsedMs / 1000).toFixed(2)}s</div>
              </li>
            ))}
          </ol>
        </details>
      )}

      <details>
        <summary>查看完整执行链路（{steps.length}条记录）</summary>
        <ol className="chat-agent-steps">
          {steps.map(step => (
            <li key={step.id}>
              <Tag>{stepKindLabels[step.kind] ?? step.kind}</Tag>
              {step.agentName && <strong>[{agentNames[step.agentName] ?? step.agentName}] </strong>}
              {step.kind === 'TOOL' && (
                <strong>
                  {step.round != null ? `第${step.round}轮 · ` : ''}
                  {toolDisplayNames[step.name ?? ''] ?? step.name ?? '工具'}{' '}
                </strong>
              )}
              {(step.kind === 'SUPERVISOR' || step.kind === 'ROUTER') && step.targetAgent && (
                <strong>→ {agentNames[step.targetAgent] ?? modeLabels[step.targetAgent] ?? step.targetAgent} · </strong>
              )}
              {step.summary}
              {step.elapsedMs != null && <span className="muted"> · {step.elapsedMs}ms</span>}
            </li>
          ))}
        </ol>
      </details>

      {tools.length > 0 && !isMulti && (
        <p className="muted">本轮工具调用：{tools.map(t => toolDisplayNames[t.name] ?? t.name).join('、')}</p>
      )}

      {waiting && (
        <Space wrap className="chat-tool-actions">
          {approved && <Button size="small" type="primary" disabled={locked} onClick={resume}>继续任务</Button>}
          <Button size="small" disabled={locked} onClick={cancel}>取消任务</Button>
        </Space>
      )}
    </section>
  );
}
