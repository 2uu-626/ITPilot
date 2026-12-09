import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';

const args = process.argv.slice(2);
const modeFlag = args[0] ?? '--fixture';
const base = (args[1] ?? (modeFlag === '--fixture' ? 'http://127.0.0.1:28680/api' : 'http://127.0.0.1:18573/api')).replace(/\/$/, '');
const outJson = args[2];
const chat = '/chat/conversations';
const primaryName = 'Qwen/Qwen3.5-35B-A3B';
const backupName = 'Qwen/Qwen3.5-4B';
const schemes = ['FIXED_WORKFLOW', 'SINGLE_AGENT', 'MULTI_AGENT', 'AUTO'];
const upstreamFailures = new Set(['MODEL_CONNECT_TIMEOUT', 'MODEL_STREAM_TIMEOUT', 'MODEL_UNAVAILABLE',
  'MODEL_SERVICE_ERROR', 'MODEL_RATE_LIMITED', 'MODEL_CIRCUIT_OPEN']);

async function api(path, method = 'GET', body, expected = 200) {
  const response = await fetch(base + path, {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(45000),
  });
  assert.equal(response.status, expected, `${method} ${path} HTTP ${response.status}`);
  if (expected === 202 || expected === 204) return undefined;
  return (await response.json()).data;
}

const createChat = () => api(chat, 'POST', undefined, 201);
const detail = id => api(`${chat}/${id}`);

async function streamTurn(conversationId, body, pathSuffix = '/messages', monitor) {
  const requestId = randomUUID();
  const started = performance.now();
  const stopMonitoring = monitor?.(conversationId, requestId);
  try {
    const response = await fetch(`${base}${chat}/${conversationId}${pathSuffix}`, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
      body: JSON.stringify({ requestId, ...body }),
      signal: AbortSignal.timeout(430000),
    });
    assert.equal(response.status, 200);
    let pending = '';
    const events = { deltaText: '', elapsedMs: 0, firstTokenMs: null };
    const decoder = new TextDecoder();
    for await (const chunk of response.body) {
      pending += decoder.decode(chunk, { stream: true });
      const frames = pending.split(/\r?\n\r?\n/);
      pending = frames.pop();
      for (const frame of frames) {
        const name = frame.match(/^event:\s*(.+)$/m)?.[1]?.trim();
        const data = frame.match(/^data:\s*(.+)$/m)?.[1];
        if (!name || !data) continue;
        const parsed = JSON.parse(data);
        (events[name] ??= []).push(parsed);
        if (name === 'delta') {
          if (events.firstTokenMs === null && parsed.text) {
            events.firstTokenMs = Math.round(performance.now() - started);
          }
          events.deltaText += parsed.text ?? '';
        }
      }
    }
    events.elapsedMs = Math.round(performance.now() - started);
    return events;
  } finally {
    await stopMonitoring?.();
  }
}

function percentile(values, p) {
  if (!values.length) return 0;
  const sorted = [...values].sort((a, b) => a - b);
  const idx = Math.min(sorted.length - 1, Math.max(0, Math.ceil((p / 100) * sorted.length) - 1));
  return sorted[idx];
}

function hasKnowledgeEvidence(tools, detailData, scheme) {
  const toolHit = tools.some(t => t.name === 'search_knowledge' && t.state === 'EXECUTED');
  const ragHit = (detailData.retrievals ?? []).some(r => (r.trace?.sources?.length ?? 0) > 0);
  if (scheme === 'AUTO' && detailData.agents?.at(-1)?.run?.executionMode === 'KNOWLEDGE_RAG') {
    return ragHit;
  }
  return toolHit || ragHit;
}

function buildTasks(ticketId) {
  const ticketNo = 'IT-' + String(ticketId).padStart(5, '0');
  return [
    // --- Original 7 Baseline Tasks ---
    {
      id: 'knowledge_simple',
      label: '简单知识问答',
      baseline7: true,
      prompt: '公司VPN动态验证码的有效期是多少秒？请依据公司知识库直接回答。',
      expectedTools: ['search_knowledge'],
      expectedAgents: ['knowledge_agent'],
      expectedAutoMode: 'KNOWLEDGE_RAG',
      approvalMode: null,
      expectsFailure: false,
      validate: (text, tools, d, scheme) => /30\s*秒|三十秒/.test(text) && hasKnowledgeEvidence(tools, d, scheme),
      validateRequirements: (text, tools, d, scheme) => /30\s*秒|三十秒/.test(text) && hasKnowledgeEvidence(tools, d, scheme),
    },
    {
      id: 'ticket_single',
      label: '单工单查询',
      baseline7: true,
      prompt: `请查询工单 ${ticketNo}（编号 ${ticketId}）的当前业务状态和标题。`,
      expectedTools: ['get_ticket'],
      expectedAgents: ['ticket_agent'],
      expectedAutoMode: 'SINGLE_AGENT',
      approvalMode: null,
      expectsFailure: false,
      validate: (text, tools) => tools.some(t => t.name === 'get_ticket' && t.state === 'EXECUTED') && /(待处理|PENDING|处理中|IN_PROGRESS)/.test(text),
      validateRequirements: (text, tools) => tools.some(t => t.name === 'get_ticket' && t.state === 'EXECUTED') && /(待处理|PENDING|处理中|IN_PROGRESS)/.test(text),
    },
    {
      id: 'ticket_multi',
      label: '多条件工单查询',
      baseline7: true,
      prompt: `先查询工单 ${ticketNo}（编号 ${ticketId}），再查询最近 5 条工单列表并汇总当前处理情况。`,
      expectedTools: ['get_ticket', 'list_tickets'],
      expectedAgents: ['ticket_agent'],
      expectedAutoMode: 'SINGLE_AGENT',
      approvalMode: null,
      expectsFailure: false,
      validate: (_text, tools) => tools.some(t => t.name === 'get_ticket' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'list_tickets' && t.state === 'EXECUTED'),
      validateRequirements: (_text, tools) => tools.some(t => t.name === 'get_ticket' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'list_tickets' && t.state === 'EXECUTED'),
    },
    {
      id: 'diagnosis_multi',
      label: '多工具故障诊断',
      baseline7: true,
      prompt: '设备 DEV-0001 连不上内网VPN，请查询该设备信息、办公网状态和VPN服务状态并给出排查结论（注明模拟数据）。',
      expectedTools: ['mcp__get_device_info', 'mcp__check_network_status', 'mcp__check_vpn_status'],
      expectedAgents: ['diagnostic_agent'],
      expectedAutoMode: 'MULTI_AGENT',
      approvalMode: null,
      expectsFailure: false,
      validate: (text, tools) => tools.some(t => t.name === 'mcp__get_device_info' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'mcp__check_vpn_status' && t.state === 'EXECUTED')
        && /模拟|SIMULATED/.test(text),
      validateRequirements: (text, tools) => tools.some(t => t.name === 'mcp__get_device_info' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'mcp__check_network_status' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'mcp__check_vpn_status' && t.state === 'EXECUTED')
        && /模拟|SIMULATED/.test(text),
    },
    {
      id: 'cross_agent_complex',
      label: '跨智能体复杂任务',
      baseline7: true,
      prompt: 'DEV-0001 VPN间歇失败，请帮我检查设备和VPN状态，检索公司VPN手册并综合给出结论（不用建工单）。',
      expectedTools: ['mcp__get_device_info', 'mcp__check_vpn_status', 'search_knowledge'],
      expectedAgents: ['diagnostic_agent', 'knowledge_agent'],
      expectedAutoMode: 'MULTI_AGENT',
      approvalMode: null,
      expectsFailure: false,
      validate: (_text, tools) => tools.some(t => t.name.startsWith('mcp__') && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'search_knowledge' && t.state === 'EXECUTED'),
      validateRequirements: (text, tools, d) => tools.some(t => t.name === 'mcp__get_device_info' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'mcp__check_vpn_status' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'search_knowledge' && t.state === 'EXECUTED')
        && (d.retrievals?.length ?? 0) > 0
        && /模拟|SIMULATED/.test(text),
    },
    {
      id: 'approval_resume',
      label: '人工审批与任务恢复',
      baseline7: true,
      prompt: `DEV-0001 VPN登录间歇失败，请核查VPN状态和公司手册后，帮我创建普通优先级工单「基准测试-${randomUUID().slice(0, 6)}」等待人工确认。`,
      expectedTools: ['mcp__check_vpn_status', 'search_knowledge', 'create_ticket'],
      expectedAgents: ['diagnostic_agent', 'knowledge_agent', 'ticket_agent'],
      expectedAutoMode: 'MULTI_AGENT',
      approvalMode: 'approve',
      expectsFailure: false,
      validate: (text, tools) => tools.some(t => t.name === 'create_ticket' && t.state === 'EXECUTED') && /IT-\d{5}/.test(text),
      validateRequirements: (text, tools, d) => tools.some(t => t.name === 'mcp__check_vpn_status' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'search_knowledge' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'create_ticket' && t.state === 'EXECUTED')
        && (d.retrievals?.length ?? 0) > 0
        && /IT-\d{5}/.test(text),
    },
    {
      id: 'exception_handling',
      label: '异常及失败场景',
      baseline7: true,
      prompt: '请查询工单 IT-9999999（编号 9999999）的状态，如果不存在请如实说明不要猜测。',
      expectedTools: ['get_ticket'],
      expectedAgents: ['ticket_agent'],
      expectedAutoMode: 'SINGLE_AGENT',
      approvalMode: null,
      expectsFailure: true,
      validate: (text, tools) => tools.some(t => t.name === 'get_ticket' && t.state === 'FAILED') && /(不存在|未找到|失败)/.test(text),
      validateRequirements: (text, tools) => tools.some(t => t.name === 'get_ticket' && t.state === 'FAILED') && /(不存在|未找到|失败)/.test(text),
    },
    // --- Extended 3 Representative Scenarios (Simple Chat, Full 3-Agent Manual+Diag+Ticket, Rejected Approval) ---
    {
      id: 'casual_chat_simple',
      label: '普通闲聊与直答',
      baseline7: false,
      prompt: '你好，请简短介绍一下你的职责。',
      expectedTools: [],
      expectedAgents: [],
      expectedAutoMode: 'DIRECT_CHAT',
      approvalMode: null,
      expectsFailure: false,
      validate: (text) => typeof text === 'string' && text.trim().length >= 6,
      validateRequirements: (text, _tools, d, scheme) => typeof text === 'string' && text.trim().length >= 6
        && (scheme !== 'AUTO' || d.agents?.at(-1)?.run?.executionMode === 'DIRECT_CHAT'),
    },
    {
      id: 'cross_agent_full_manual',
      label: '全链路诊断+手册+建单',
      baseline7: false,
      prompt: `我的电脑DEV-0001 VPN连接不上，帮我检查设备、网络和VPN服务状态，再查一下公司的处理手册。如果不能解决，就帮我创建高优先级工单「全链路-${randomUUID().slice(0, 6)}」。`,
      expectedTools: ['mcp__get_device_info', 'mcp__check_network_status', 'mcp__check_vpn_status', 'search_knowledge', 'create_ticket'],
      expectedAgents: ['diagnostic_agent', 'knowledge_agent', 'ticket_agent'],
      expectedAutoMode: 'MULTI_AGENT',
      approvalMode: 'approve',
      expectsFailure: false,
      validate: (text, tools) => tools.some(t => t.name === 'create_ticket' && t.state === 'EXECUTED') && /IT-\d{5}/.test(text),
      validateRequirements: (text, tools, d) => tools.some(t => t.name === 'mcp__get_device_info' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'mcp__check_network_status' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'mcp__check_vpn_status' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'search_knowledge' && t.state === 'EXECUTED')
        && tools.some(t => t.name === 'create_ticket' && t.state === 'EXECUTED')
        && (d.retrievals?.length ?? 0) > 0
        && /IT-\d{5}/.test(text) && /模拟|SIMULATED/.test(text),
    },
    {
      id: 'approval_rejected',
      label: '人工审批拒绝控制',
      baseline7: false,
      prompt: `请帮我创建一个普通优先级工单，标题为「拒绝测试-${randomUUID().slice(0, 6)}」，描述为测试人工拒绝审批，不需要做设备诊断。`,
      expectedTools: ['create_ticket'],
      expectedAgents: ['ticket_agent'],
      expectedAutoMode: 'SINGLE_AGENT',
      approvalMode: 'reject',
      expectsFailure: false,
      validate: (_text, tools, d) => tools.some(t => t.name === 'create_ticket' && t.state === 'CANCELLED')
        && (d.agents?.at(-1)?.run?.state === 'CANCELLED'),
      validateRequirements: (_text, tools, d) => tools.some(t => t.name === 'create_ticket' && t.state === 'CANCELLED')
        && (d.agents?.at(-1)?.run?.state === 'CANCELLED'),
    },
  ];
}

function summarize(scheme, rows) {
  const count = rows.length;
  if (!count) return null;
  const latencies = rows.map(r => r.elapsedMs);
  const ttfts = rows.map(r => r.firstTokenMs).filter(v => v != null && v > 0);
  const routingRows = rows.filter(r => r.routingAccuracy !== null);
  const approveTasks = rows.filter(r => r.approvalMode === 'approve');
  const outcomeCounts = {};
  for (const r of rows.filter(r => r.approvalOutcome !== null)) {
    outcomeCounts[r.approvalOutcome] = (outcomeCounts[r.approvalOutcome] ?? 0) + 1;
  }
  const actualPromptRows = rows.map(r => r.actualPromptTokens).filter(v => v != null);
  const actualCompRows = rows.map(r => r.actualCompletionTokens).filter(v => v != null);
  return {
    scheme,
    taskCount: count,
    completionRate: +(rows.filter(r => r.completed).length / count * 100).toFixed(1),
    requirementFulfillmentRate: +(rows.filter(r => r.requirementsMet).length / count * 100).toFixed(1),
    toolAccuracy: +(rows.reduce((s, r) => s + r.toolAccuracy, 0) / count * 100).toFixed(1),
    routingAccuracy: routingRows.length ? +(routingRows.reduce((s, r) => s + r.routingAccuracy, 0) / routingRows.length * 100).toFixed(1) : null,
    avgMs: Math.round(latencies.reduce((s, v) => s + v, 0) / count),
    p50Ms: percentile(latencies, 50),
    p95Ms: percentile(latencies, 95),
    avgFirstTokenMs: ttfts.length ? Math.round(ttfts.reduce((s, v) => s + v, 0) / ttfts.length) : null,
    avgActualPromptTokens: actualPromptRows.length ? Math.round(actualPromptRows.reduce((s, v) => s + v, 0) / actualPromptRows.length) : null,
    avgActualCompletionTokens: actualCompRows.length ? Math.round(actualCompRows.reduce((s, v) => s + v, 0) / actualCompRows.length) : null,
    avgEstimatedInputTokens: Math.round(rows.reduce((s, r) => s + r.estimatedInputTokens, 0) / count),
    avgToolSchemaTokens: Math.round(rows.reduce((s, r) => s + r.toolSchemaTokens, 0) / count),
    avgModelCalls: +(rows.reduce((s, r) => s + r.modelCalls, 0) / count).toFixed(2),
    totalInvalidCalls: rows.reduce((s, r) => s + r.invalidCalls, 0),
    timeoutRate: +(rows.filter(r => r.timedOut).length / count * 100).toFixed(1),
    approvalSuccessRate: approveTasks.length ? +(approveTasks.filter(r => r.approvalOutcome === 'APPROVED_COMPLETED').length / approveTasks.length * 100).toFixed(1) : null,
    approvalOutcomeBreakdown: outcomeCounts,
  };
}

async function runSuite(scheme, tasks, monitor) {
  const results = [];
  for (const task of tasks) {
    const ticketsBefore = (await api('/tickets')).length;
    const conv = await createChat();
    let events = await streamTurn(conv.id, { text: task.prompt, mode: scheme, knowledgeId: task.knowledgeId }, '/messages', monitor);
    let d = await detail(conv.id);
    let approvalOutcome = null;

    if (task.approvalMode) {
      const pending = d.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
      const run = d.agents?.at(-1)?.run;
      if (pending && run?.state === 'WAITING_APPROVAL') {
        const approveFlag = task.approvalMode === 'approve';
        const decided = await api(`${chat}/${conv.id}/tools/${pending.id}/decision`, 'POST', { approve: approveFlag });
        if (!approveFlag) {
          d = await detail(conv.id);
          const ticketsAfter = (await api('/tickets')).length;
          approvalOutcome = (decided.state === 'CANCELLED' && ticketsAfter === ticketsBefore)
            ? 'USER_REJECTED' : 'APPROVAL_EXECUTION_FAILED';
        } else if (decided.state === 'EXECUTED') {
          const resumed = await streamTurn(conv.id, {}, `/agents/${run.id}/resume`);
          events.deltaText += '\n' + resumed.deltaText;
          events.elapsedMs += resumed.elapsedMs;
          d = await detail(conv.id);
          const afterRun = d.agents?.at(-1)?.run;
          approvalOutcome = afterRun?.state === 'COMPLETED' && d.tools.filter(t => t.name === 'create_ticket').length === 1
            ? 'APPROVED_COMPLETED' : 'APPROVAL_EXECUTION_FAILED';
        } else {
          approvalOutcome = 'APPROVAL_EXECUTION_FAILED';
        }
      } else if (run?.state === 'FAILED') {
        approvalOutcome = 'NOT_ENTERED_TASK_FAILED';
      } else {
        approvalOutcome = 'NOT_ENTERED_NO_PROPOSAL';
      }
    }

    const doneState = events.done?.at(-1)?.state;
    const run = d.agents?.at(-1)?.run;
    const tools = d.tools ?? [];
    const expectedUsedTools = tools.filter(t => t.state === 'EXECUTED'
      || (task.expectsFailure && t.state === 'FAILED')
      || (task.approvalMode === 'reject' && t.state === 'CANCELLED'));
    const toolHits = task.expectedTools.filter(name => {
      if (name === 'search_knowledge' && run?.executionMode === 'KNOWLEDGE_RAG') {
        return (d.retrievals ?? []).some(r => (r.trace?.sources?.length ?? 0) > 0);
      }
      return expectedUsedTools.some(t => t.name === name);
    }).length;
    const toolAccuracy = task.expectedTools.length ? toolHits / task.expectedTools.length : 1;
    const invalidCalls = tools.filter(t => t.state === 'FAILED' && (!task.expectsFailure || t.name !== 'get_ticket')).length;

    let routingAccuracy = null;
    if (scheme === 'MULTI_AGENT' || scheme === 'FIXED_WORKFLOW') {
      const actualAgents = (run?.stateSnapshot?.completedTasks ?? []).map(t => t.agentId);
      if (task.expectedAgents.length) {
        const hits = task.expectedAgents.filter(a => actualAgents.includes(a)).length;
        const extras = actualAgents.filter(a => !task.expectedAgents.includes(a)).length;
        routingAccuracy = Math.max(0, (hits - extras * 0.5) / task.expectedAgents.length);
      } else {
        routingAccuracy = actualAgents.length === 0 ? 1 : 0.5;
      }
    } else if (scheme === 'AUTO') {
      const modeMatch = run?.executionMode === task.expectedAutoMode ? 1 : 0;
      if (task.expectedAutoMode === 'MULTI_AGENT' && modeMatch) {
        const actualAgents = (run?.stateSnapshot?.completedTasks ?? []).map(t => t.agentId);
        const hits = task.expectedAgents.filter(a => actualAgents.includes(a)).length;
        routingAccuracy = task.expectedAgents.length ? hits / task.expectedAgents.length : 1;
      } else {
        routingAccuracy = modeMatch;
      }
    }

    const hasActualPrompt = d.messages.some(m => m.usage?.promptTokens != null);
    const hasActualCompletion = d.messages.some(m => m.usage?.completionTokens != null);
    const actualPromptTokens = hasActualPrompt
      ? d.messages.reduce((s, m) => s + (m.usage?.promptTokens ?? 0), 0)
      : null;
    const actualCompletionTokens = hasActualCompletion
      ? d.messages.reduce((s, m) => s + (m.usage?.completionTokens ?? 0), 0)
      : null;
    const ctxInputs = (d.contextTraces ?? []).flatMap(ct => ct.inputs ?? []);
    const estimatedInputTokens = ctxInputs.reduce((s, inp) => s + (inp.estimatedInput ?? 0), 0);
    const toolSchemaTokens = ctxInputs.reduce((s, inp) => s + (inp.toolSchemaTokens ?? 0), 0);
    const modelCalls = ctxInputs.length || d.messages.filter(m => m.role === 'ASSISTANT').length;
    const timedOut = /TIMEOUT/.test(run?.failureKind ?? '');
    const expectedTerminalDone = task.approvalMode === 'reject'
      ? approvalOutcome === 'USER_REJECTED'
      : doneState === 'COMPLETE' && !timedOut && approvalOutcome !== 'APPROVAL_EXECUTION_FAILED' && approvalOutcome !== 'NOT_ENTERED_TASK_FAILED';
    const completed = expectedTerminalDone && task.validate(events.deltaText, tools, d, scheme);
    const requirementsMet = expectedTerminalDone && task.validateRequirements(events.deltaText, tools, d, scheme);

    results.push({
      taskId: task.id,
      label: task.label,
      baseline7: task.baseline7,
      approvalMode: task.approvalMode,
      resolvedMode: run?.executionMode ?? scheme,
      completed,
      requirementsMet,
      toolAccuracy,
      routingAccuracy,
      elapsedMs: run?.elapsedMs ?? events.elapsedMs,
      firstTokenMs: run?.firstTokenMs ?? events.firstTokenMs,
      actualPromptTokens,
      actualCompletionTokens,
      estimatedInputTokens,
      toolSchemaTokens,
      modelCalls,
      invalidCalls,
      timedOut,
      approvalOutcome,
      conversationId: conv.id,
      runState: run?.state ?? null,
      failureKind: run?.failureKind ?? events.error?.at(-1)?.failureKind ?? null,
      agentIds: (run?.stateSnapshot?.completedTasks ?? []).map(item => item.agentId),
      executedTools: tools.filter(tool => tool.state === 'EXECUTED').map(tool => tool.name),
      sourceDocuments: [...new Set((d.retrievals ?? []).flatMap(item =>
        (item.trace?.sources ?? []).map(source => source.documentName).filter(Boolean)))],
      answer: events.deltaText,
    });
    console.error(`[${scheme}] ${task.id} (${run?.executionMode ?? scheme}) completed=${completed} reqMet=${requirementsMet} ms=${run?.elapsedMs ?? events.elapsedMs} ttft=${run?.firstTokenMs ?? events.firstTokenMs} app=${approvalOutcome ?? '-'}`);
  }

  return {
    scheme,
    tasks: results,
    summaryBaseline7: summarize(scheme, results.filter(r => r.baseline7)),
    summary: summarize(scheme, results),
  };
}

function makeFixtureToolCall(name, argsObj) {
  return { id: 'call_' + randomUUID().slice(0, 6), type: 'function', function: { name, arguments: JSON.stringify(argsObj) } };
}

function writeFixtureSse(res, modelName, promptMessages, { text, toolCalls }) {
  const promptChars = JSON.stringify(promptMessages).length;
  const promptTokens = Math.ceil(promptChars / 3);
  const outText = text ?? JSON.stringify(toolCalls ?? []);
  const completionTokens = Math.max(12, Math.ceil(outText.length / 3));
  const chunk = (delta, finish_reason, usage) => 'data: ' + JSON.stringify({
    id: 'bench-' + randomUUID().slice(0, 6),
    object: 'chat.completion.chunk',
    created: 1,
    model: modelName,
    choices: [{ index: 0, delta, finish_reason }],
    ...(usage ? { usage } : {}),
  }) + '\n\n';
  res.setHeader('content-type', 'text/event-stream');
  if (toolCalls?.length) {
    res.write(chunk({ role: 'assistant', tool_calls: toolCalls.map((c, index) => ({ ...c, index })) }, null));
    res.end(chunk({}, 'tool_calls', { prompt_tokens: promptTokens, completion_tokens: completionTokens, total_tokens: promptTokens + completionTokens }) + 'data: [DONE]\n\n');
  } else {
    res.write(chunk({ role: 'assistant', content: text }, null));
    res.end(chunk({}, 'stop', { prompt_tokens: promptTokens, completion_tokens: completionTokens, total_tokens: promptTokens + completionTokens }) + 'data: [DONE]\n\n');
  }
}

function liveTasks() {
  const tasks = buildTasks(8);
  const get = id => tasks.find(task => task.id === id);
  const readOnly = {
    ...get('cross_agent_complex'),
    id: 'three_agents_read_only',
    prompt: 'DEV-0001的VPN间歇失败。请依次查设备和VPN模拟状态、从手册检索一次VPN动态验证码有效期、查询已有工单IT-00008（数字ID 8）的状态。每项有结果就交给下一位专家，最后简短汇总三项。只读，不创建或修改工单。',
    expectedTools: ['mcp__get_device_info', 'mcp__check_vpn_status', 'search_knowledge', 'get_ticket'],
    expectedAgents: ['diagnostic_agent', 'knowledge_agent', 'ticket_agent'],
  };
  readOnly.validate = readOnly.validateRequirements = (text, tools, d, scheme) =>
    readOnly.expectedTools.every(name => tools.some(tool => tool.name === name && tool.state === 'EXECUTED'))
      && d.retrievals.some(item => item.trace?.sources?.length)
      && /模拟|SIMULATED/.test(text)
      && (scheme !== 'MULTI_AGENT' || readOnly.expectedAgents.every(id =>
        d.agents.at(-1)?.run.stateSnapshot?.completedTasks?.some(task => task.agentId === id)));
  const rag = get('knowledge_simple');
  const ticket = get('ticket_single');
  return {
    smoke: [['DIRECT_CHAT', get('casual_chat_simple')], ['KNOWLEDGE_RAG', { ...rag, knowledgeId: 1 }],
      ['SINGLE_AGENT', ticket], ['MULTI_AGENT', readOnly]],
    comparison: [rag, ticket, readOnly],
  };
}

const pricing = {
  source: 'https://www.siliconflow.cn/models/Qwen%2FQwen3.5-35B-A3B',
  backupSource: 'https://www.siliconflow.cn/models/Qwen%2FQwen3.5-4B',
  unit: 'CNY per million tokens',
  [primaryName]: { standard: [0.4, 3.2], long: [1.6, 12.8], longStartsAt: 128000 },
  [backupName]: { standard: [0, 0], long: [0, 0], longStartsAt: 128000 },
};

function measuredUsage(calls) {
  const upstream = calls.filter(call => call.status !== 'CIRCUIT_OPEN');
  const reported = upstream.filter(call => call.actualPromptTokens != null && call.actualCompletionTokens != null
    && (call.actualPromptTokens > 0 || call.actualCompletionTokens > 0));
  const rated = reported.filter(call => pricing[call.modelName]);
  const observedCost = rated.reduce((sum, call) => {
    const rates = pricing[call.modelName];
    const [input, output] = call.actualPromptTokens >= rates.longStartsAt ? rates.long : rates.standard;
    return sum + (input * call.actualPromptTokens + output * call.actualCompletionTokens) / 1e6;
  }, 0);
  return {
    input: reported.length ? reported.reduce((sum, call) => sum + call.actualPromptTokens, 0) : null,
    output: reported.length ? reported.reduce((sum, call) => sum + call.actualCompletionTokens, 0) : null,
    upstreamCalls: upstream.length, callsWithUsage: reported.length, unpricedCalls: reported.length - rated.length,
    estimatedObservedCostCny: rated.length ? +observedCost.toFixed(8) : null,
    fullCostKnown: upstream.length > 0 && upstream.length === rated.length,
  };
}

function watchProvider(obs, conversationId, requestId, onStop) {
  let pending;
  let stopped = false;
  const timer = setInterval(() => {
    if (pending || stopped) return;
    pending = (async () => {
      const { recentCalls } = await obs();
      const last = recentCalls.filter(call => call.conversationId === conversationId)
        .sort((a, b) => b.id - a.id).slice(0, 2);
      if (last.length !== 2 || !last.every(call => upstreamFailures.has(call.failureKind))) return;
      stopped = true;
      onStop('Two consecutive upstream failures in the same case. Cancelling remaining requests.');
      await api(`${chat}/${conversationId}/turns/${requestId}/stop`, 'POST', undefined, 202);
    })().catch(error => console.error(`Benchmark provider watch: ${error.message}`))
      .finally(() => { pending = undefined; });
  }, 3000);
  return async () => { clearInterval(timer); await pending; };
}

async function runGuardedLive() {
  assert.ok(outJson, 'Use a new report filename as the third argument');
  const smoke = modeFlag === '--smoke';
  const tasks = liveTasks();
  const repeats = smoke ? 1 : Number(args[3] ?? 2);
  assert.ok(Number.isInteger(repeats) && repeats >= 1 && repeats <= 5, 'Repeat count must be between 1 and 5');
  const report = { startedAt: new Date().toISOString(), mode: modeFlag, primaryModel: primaryName,
    backupModel: backupName, pricing, repeats, runs: [], boundaries: [], stopReason: null };
  const obs = () => api('/ai/models/observability?limit=100');
  const save = () => writeFile(outJson, JSON.stringify(report, null, 2) + '\n');
  await writeFile(outJson, JSON.stringify(report, null, 2), { flag: 'wx' });
  let consecutiveBad = 0;
  function selectable(items, name) {
    const model = items.find(row => row.modelName === name && row.enabled && row.configured);
    assert.ok(model, `Enabled configured model required: ${name}`);
    return model.id;
  }
  try {
    const models = await api('/ai/models');
    const primary = selectable(models, primaryName), backup = selectable(models, backupName);
    const routes = await api('/ai/models/routing');
    assert.equal(routes.length, 8);
    assert.ok(routes.every(rule => rule.primaryModelId === primary && rule.fallbackModelId === backup),
      'All eight roles must have the intended primary and fallback');
    report.routes = routes.map(({ role, primaryModelId, fallbackModelId }) => ({ role, primaryModelId, fallbackModelId }));
    async function boundary(label) {
      const before = (await obs()).models.filter(model => [primary, backup].includes(model.modelId));
      assert.equal(before.length, 2);
      assert.ok(before.every(model => model.circuitState === 'CLOSED'),
        `Circuit not healthy at boundary ${label}, leaving recovery to Resilience4j`);
      const after = [];
      for (const model of before) {
        const reset = await api(`/ai/models/${model.modelId}/reset-circuit`, 'POST');
        assert.equal(reset.circuitState, 'CLOSED');
        after.push(reset);
      }
      report.boundaries.push({ label, before: before.map(({ modelId, circuitState }) => ({ modelId, circuitState })), after });
      await save();
    }
    async function one(scheme, task, repeat) {
      const before = await obs();
      const watermark = before.recentCalls[0]?.id ?? 0;
      let interrupted = null;
      const monitor = (id, requestId) => watchProvider(obs, id, requestId, reason => { interrupted = reason; });
      const row = (await runSuite(scheme, [task], monitor)).tasks[0];
      const after = await obs();
      const fullWindow = after.recentCalls.length === 100
        && after.recentCalls.at(-1).id > watermark;
      const calls = after.recentCalls.filter(call => call.id > watermark && call.conversationId === row.conversationId)
        .sort((a, b) => a.id - b.id);
      const fallback = calls.some(call => call.isFallback || call.modelName !== primaryName);
      const eligible = calls.some(call => call.status !== 'CIRCUIT_OPEN') && !fullWindow && !fallback;
      const usage = measuredUsage(calls);
      report.runs.push({ repeat, scheme, ...row, fallback, eligible, fullWindow, usage, calls,
        actualPromptTokens: usage.input, actualCompletionTokens: usage.output, modelCalls: usage.upstreamCalls });
      await save();
      if (interrupted) throw new Error(interrupted);
      const unhealthy = upstreamFailures.has(row.failureKind) || calls.some(call => upstreamFailures.has(call.failureKind));
      consecutiveBad = unhealthy ? consecutiveBad + 1 : 0;
      const open = after.models.some(model => [primary, backup].includes(model.modelId) && model.circuitState !== 'CLOSED');
      if (open || consecutiveBad >= 2) throw new Error(open
        ? 'Provider circuit is not CLOSED. Remaining cases cancelled.'
        : 'Two consecutive cases with provider failures. Remaining cases cancelled.');
      return row.completed && row.requirementsMet && eligible;
    }
    if (smoke) {
      await boundary('smoke');
      const passed = [];
      const previous = args[4] ? JSON.parse(await readFile(args[4], 'utf8')) : null;
      if (previous) {
        assert.ok(previous.mode === '--smoke' && previous.primaryModel === primaryName && previous.backupModel === backupName
          && previous.stopReason?.startsWith('Smoke acceptance gate failed'), 'Only retry missing cases from a finished smoke gate');
        report.priorSmokeReport = args[4];
      }
      for (const [scheme, task] of tasks.smoke) {
        const carried = previous?.runs.find(row => row.scheme === scheme && row.taskId === task.id
          && row.completed && row.requirementsMet && row.eligible);
        if (carried) {
          report.runs.push(carried);
          passed.push(true);
          await save();
        } else {
          passed.push(await one(scheme, task, 1));
        }
      }
      assert.ok(passed.every(Boolean), 'Smoke acceptance gate failed. Do not start a formal comparison.');
    } else {
      assert.ok(args[4], 'Pass the completed smoke report path as the fifth argument');
      const gate = JSON.parse(await readFile(args[4], 'utf8'));
      assert.ok(gate.mode === '--smoke' && gate.primaryModel === primaryName && gate.backupModel === backupName
        && gate.state === 'COMPLETED' && gate.runs.length === tasks.smoke.length
        && gate.runs.every(row => row.completed && row.requirementsMet && row.eligible), 'Valid passing smoke report required');
      for (let repeat = 1; repeat <= repeats; repeat++) {
        const order = repeat % 2 === 0 ? [...schemes].reverse() : schemes;
        for (const scheme of modeFlag === '--variance' ? ['AUTO'] : order) {
          await boundary(`repeat ${repeat} ${scheme}`);
          for (const task of tasks.comparison) await one(scheme, task, repeat);
        }
      }
    }
    report.state = 'COMPLETED';
  } catch (error) {
    report.state = 'STOPPED';
    report.stopReason = error.message;
    process.exitCode = 1;
    console.error(error.message);
  } finally {
    report.finishedAt = new Date().toISOString();
    report.usage = measuredUsage(report.runs.flatMap(row => row.calls));
    report.summaries = schemes.map(scheme => summarize(scheme, report.runs.filter(row => row.scheme === scheme && row.eligible)))
      .filter(Boolean);
    await save();
  }
}

async function main() {
  if (['--live', '--variance', '--smoke'].includes(modeFlag)) {
    await runGuardedLive();
    return;
  }
  assert.equal(modeFlag, '--fixture', 'Mode must be --fixture, --smoke, --live or --variance');

  let server = null;
  let ticketId = 7;

  if (modeFlag === '--fixture') {
    const modelView = await api('/ai/model');
    assert.equal(modelView.model, 'agent-fixture');
    const created = await api('/tickets', 'POST', { title: 'Bench-Seed-' + randomUUID().slice(0, 6), description: 'Bench seed', priority: 'NORMAL' }, 201);
    ticketId = created.id;

    server = createServer(async (req, res) => {
      try {
        let raw = '';
        for await (const chunk of req) raw += chunk;
        const input = JSON.parse(raw);
        const msgs = input.messages ?? [];
        const sys = msgs[0]?.content ?? '';
        const lastUser = [...msgs].reverse().find(m => m.role === 'user')?.content ?? '';
        const obs = msgs.filter(m => m.role === 'tool').map(m => JSON.parse(m.content));

        if (sys.includes('以当前检索片段作为企业流程和事实的依据')) {
          return writeFixtureSse(res, input.model, msgs, { text: '根据企业知识库，公司VPN动态验证码有效期为 30 秒。' });
        }
        if (sys.includes('你是ITPilot企业IT智能服务台的中文助手')) {
          return writeFixtureSse(res, input.model, msgs, { text: '你好！我是ITPilot企业IT智能服务台助手，可以帮助你解答IT政策、排查故障及办理工单。' });
        }
        if (sys.includes('你是ITPilot，企业内部IT服务台的中文智能助手')) {
          if (lastUser.includes('系统恢复同一任务')) {
            return writeFixtureSse(res, input.model, msgs, { text: `工单已审批创建，编号为 IT-${String(JSON.parse(lastUser.split('\n').at(-1)).result.id).padStart(5, '0')}，状态为待处理（PENDING），前置诊断来自模拟企业数据。` });
          }
          if (lastUser.includes('简短介绍')) return writeFixtureSse(res, input.model, msgs, { text: '你好！我是ITPilot智能服务台。' });
          if (lastUser.includes('不需要做设备诊断') && !obs.length) {
            return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('create_ticket', { title: '拒绝测试工单-' + randomUUID().slice(0, 6), description: '测试拒绝审批', priority: 'NORMAL' })] });
          }
          if (lastUser.includes('有效期') && !obs.length) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('search_knowledge', { query: 'VPN 验证码' })] });
          if (lastUser.includes('有效期')) return writeFixtureSse(res, input.model, msgs, { text: '动态验证码有效期为 30 秒。' });
          if (lastUser.includes('9999999') && !obs.length) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('get_ticket', { ticketId: 9999999 })] });
          if (lastUser.includes('9999999')) return writeFixtureSse(res, input.model, msgs, { text: '工单 IT-9999999 不存在。' });
          if (lastUser.includes('最近 5 条') && !obs.length) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('get_ticket', { ticketId }), makeFixtureToolCall('list_tickets', { limit: 5 })] });
          if (lastUser.includes('最近 5 条')) return writeFixtureSse(res, input.model, msgs, { text: '已查询目标工单及列表，当前状态为待处理（PENDING）。' });
          if (lastUser.includes('业务状态') && !obs.length) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('get_ticket', { ticketId })] });
          if (lastUser.includes('业务状态')) return writeFixtureSse(res, input.model, msgs, { text: `工单 IT-${String(ticketId).padStart(5, '0')} 状态为待处理（PENDING）。` });
          if (lastUser.includes('普通优先级工单') || lastUser.includes('高优先级工单')) {
            if (!obs.length) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('mcp__get_device_info', { deviceId: 'DEV-0001' }), makeFixtureToolCall('mcp__check_network_status', {}), makeFixtureToolCall('mcp__check_vpn_status', {}), makeFixtureToolCall('search_knowledge', { query: 'VPN' })] });
            return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('create_ticket', { title: '基准测试工单-' + randomUUID().slice(0, 6), description: 'VPN DEGRADED 模拟数据', priority: lastUser.includes('高优先级') ? 'HIGH' : 'NORMAL' })] });
          }
          if (lastUser.includes('检索公司VPN手册') && !obs.length) {
            return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('mcp__get_device_info', { deviceId: 'DEV-0001' }), makeFixtureToolCall('mcp__check_vpn_status', {}), makeFixtureToolCall('search_knowledge', { query: 'VPN' })] });
          }
          if (!obs.length) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('mcp__get_device_info', { deviceId: 'DEV-0001' }), makeFixtureToolCall('mcp__check_network_status', {}), makeFixtureToolCall('mcp__check_vpn_status', {})] });
          return writeFixtureSse(res, input.model, msgs, { text: '诊断完成，DEV-0001在线，VPN为DEGRADED，均为模拟企业数据。' });
        }

        if (sys.includes('主管智能体') && lastUser.includes('结构化调度决策')) {
          const st = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
          const reqText = st.originalRequest ?? '';
          const done = (st.completedTasks ?? []).map(t => t.agentId);
          if (st.approvalStatus?.state === 'EXECUTED') {
            return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '汇总', nextNode: 'synthesize', goal: '汇总', parameters: {}, stopCondition: 'ok', reason: '审批已执行', useLastAgentAnswer: false, question: null }) });
          }
          if (reqText.includes('简短介绍')) {
            return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'SIMPLE', intent: '闲聊', nextNode: 'synthesize', goal: '直答', parameters: {}, stopCondition: 'ok', reason: '无需工具', useLastAgentAnswer: false, question: null }) });
          }
          if (reqText.includes('有效期') && !done.includes('knowledge_agent')) {
            return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'SIMPLE', intent: '知识问答', nextNode: 'knowledge_agent', goal: '查VPN验证码', parameters: {}, stopCondition: 'ok', reason: '纯知识问答', useLastAgentAnswer: true, question: null }) });
          }
          if ((reqText.includes('业务状态') || reqText.includes('最近 5 条') || reqText.includes('9999999') || reqText.includes('不需要做设备诊断')) && !done.includes('ticket_agent')) {
            return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'SIMPLE', intent: '工单', nextNode: 'ticket_agent', goal: reqText, parameters: {}, stopCondition: 'ok', reason: '工单类请求', useLastAgentAnswer: true, question: null }) });
          }
          if ((reqText.includes('DEV-0001')) && !done.includes('diagnostic_agent')) {
            return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'MEDIUM', intent: '诊断', nextNode: 'diagnostic_agent', goal: '排查DEV-0001', parameters: {}, stopCondition: 'ok', reason: '诊断故障', useLastAgentAnswer: !reqText.includes('手册'), question: null }) });
          }
          if ((reqText.includes('手册')) && !done.includes('knowledge_agent')) {
            return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '手册', nextNode: 'knowledge_agent', goal: '查VPN手册', parameters: {}, stopCondition: 'ok', reason: '补充手册', useLastAgentAnswer: false, question: null }) });
          }
          if ((reqText.includes('普通优先级工单') || reqText.includes('高优先级工单')) && !done.includes('ticket_agent')) {
            return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '建单', nextNode: 'ticket_agent', goal: '创建工单', parameters: {}, stopCondition: 'ok', reason: '升级工单', useLastAgentAnswer: false, question: null }) });
          }
          return writeFixtureSse(res, input.model, msgs, { text: JSON.stringify({ complexity: 'SIMPLE', intent: '汇总', nextNode: 'synthesize', goal: '汇总', parameters: {}, stopCondition: 'ok', reason: '证据齐备', useLastAgentAnswer: done.length === 1, question: null }) });
        }

        if (sys.includes('【知识库专家】')) {
          if (!obs.length) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('search_knowledge', { query: 'VPN' })] });
          return writeFixtureSse(res, input.model, msgs, { text: '根据公司手册，VPN动态验证码有效期为 30 秒，服务端降级需创建高优先级工单。' });
        }
        if (sys.includes('【故障诊断专家】')) {
          if (!obs.length) {
            return writeFixtureSse(res, input.model, msgs, { toolCalls: [
              makeFixtureToolCall('mcp__get_device_info', { deviceId: 'DEV-0001' }),
              makeFixtureToolCall('mcp__check_network_status', {}),
              makeFixtureToolCall('mcp__check_vpn_status', {}),
            ] });
          }
          return writeFixtureSse(res, input.model, msgs, { text: '故障现象：VPN连接异常\n已执行检查：设备、办公网、VPN\n相关证据：DEV-0001在线，VPN为DEGRADED（模拟企业数据）\n可能原因：VPN网关降级\n处理建议：查看手册或升级工单\n未解决问题：VPN间歇失败\n是否需要人工介入：是' });
        }
        if (sys.includes('【工单管理专家】')) {
          if (!obs.length) {
            if (lastUser.includes('9999999')) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('get_ticket', { ticketId: 9999999 })] });
            if (lastUser.includes('最近 5 条')) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('get_ticket', { ticketId }), makeFixtureToolCall('list_tickets', { limit: 5 })] });
            if (lastUser.includes('业务状态')) return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('get_ticket', { ticketId })] });
            return writeFixtureSse(res, input.model, msgs, { toolCalls: [makeFixtureToolCall('create_ticket', { title: '基准测试工单-' + randomUUID().slice(0, 6), description: 'VPN DEGRADED 模拟数据', priority: lastUser.includes('高优先级') ? 'HIGH' : 'NORMAL' })] });
          }
          if (obs[0]?.state === 'FAILED') return writeFixtureSse(res, input.model, msgs, { text: '工单 IT-9999999 不存在。' });
          return writeFixtureSse(res, input.model, msgs, { text: `工单 IT-${String(ticketId).padStart(5, '0')} 状态为待处理（PENDING）。` });
        }
        const syn = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
        if (syn.originalRequest?.includes('简短介绍')) {
          return writeFixtureSse(res, input.model, msgs, { text: '你好！我是ITPilot企业IT智能服务台，可以协助排查故障与处理工单。' });
        }
        if (syn.originalRequest?.includes('9999999')) {
          return writeFixtureSse(res, input.model, msgs, { text: '工单 IT-9999999 不存在，已核查数据库。' });
        }
        if (syn.ticketInfo?.ticketNumber) {
          return writeFixtureSse(res, input.model, msgs, { text: `已完成：工单 ${syn.ticketInfo.ticketNumber} 状态为待处理（PENDING），模拟企业数据诊断正常，已核查手册。` });
        }
        if (syn.originalRequest?.includes('业务状态') || syn.ticketInfo?.status) {
          return writeFixtureSse(res, input.model, msgs, { text: '已核查目标工单，当前状态为待处理（PENDING）；模拟企业数据已记录。' });
        }
        return writeFixtureSse(res, input.model, msgs, { text: '综合完成：VPN验证码有效期30秒；模拟企业数据中DEV-0001在线且VPN降级。' });
      } catch (err) {
        console.error(err);
        res.writeHead(422).end('{}');
      }
    });
    await new Promise(resolve => server.listen(28581, '127.0.0.1', resolve));
  }

  try {
    const tasks = buildTasks(ticketId);
    const reports = [];
    for (const scheme of schemes) {
      reports.push(await runSuite(scheme, tasks));
      if (outJson) await writeFile(outJson, JSON.stringify(reports, null, 2));
    }
    console.log(JSON.stringify(reports, null, 2));
  } finally {
    if (server) {
      server.closeAllConnections();
      await new Promise(resolve => server.close(resolve));
    }
  }
}

main();
