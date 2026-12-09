import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { createServer } from 'node:http';
import { createRequire } from 'node:module';
import { setTimeout as sleep } from 'node:timers/promises';

const require = createRequire('C:/Users/Administrator/Desktop/ITPilot/.tools/qa/package.json');
const { Client } = require('pg');

const args = process.argv.slice(2);
const mode = args[0] ?? '--fixture';
const base = (args[1] ?? (mode === '--live' ? 'http://127.0.0.1:18573/api' : 'http://127.0.0.1:28680/api')).replace(/\/$/, '');
const pgPort = Number(args[2] ?? 28644);
const chat = '/chat/conversations';

async function api(path, method = 'GET', body, expected = 200) {
  const response = await fetch(base + path, {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(45000),
  });
  const text = await response.text();
  if (expected !== null) {
    assert.equal(response.status, expected, `${method} ${path} expected HTTP ${expected}, got ${response.status}: ${text}`);
  }
  if (response.status === 202 || response.status === 204 || !text) return undefined;
  return JSON.parse(text).data;
}

const createChat = () => api(chat, 'POST', undefined, 201);
const detail = id => api(`${chat}/${id}`);

async function streamTurn(conversationId, body, { pathSuffix = '/messages', timeoutMs = 430000 } = {}) {
  const requestId = randomUUID();
  const started = performance.now();
  const response = await fetch(`${base}${chat}/${conversationId}${pathSuffix}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify({ requestId, ...body }),
    signal: AbortSignal.timeout(timeoutMs),
  });
  assert.equal(response.status, 200);
  let pending = '';
  const events = { deltaText: '', firstTokenMs: null };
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
}

function makeToolCall(name, argsObj) {
  return {
    id: 'call_' + randomUUID().slice(0, 8),
    type: 'function',
    function: { name, arguments: JSON.stringify(argsObj) },
  };
}

function writeSse(res, modelName, { text, toolCalls, usage = true }) {
  const chunk = (delta, finish_reason, u) => 'data: ' + JSON.stringify({
    id: 'gov-' + randomUUID().slice(0, 6),
    object: 'chat.completion.chunk',
    created: 1,
    model: modelName,
    choices: [{ index: 0, delta, finish_reason }],
    ...(u ? { usage: u } : {}),
  }) + '\n\n';
  res.setHeader('content-type', 'text/event-stream');
  const u = usage ? { prompt_tokens: 120, completion_tokens: 24, total_tokens: 144 } : undefined;
  if (toolCalls?.length) {
    res.write(chunk({ role: 'assistant', tool_calls: toolCalls.map((c, idx) => ({ ...c, index: idx })) }, null));
    res.end(chunk({}, 'tool_calls', u) + 'data: [DONE]\n\n');
  } else {
    res.write(chunk({ role: 'assistant', content: text ?? '' }, null));
    res.end(chunk({}, 'stop', u) + 'data: [DONE]\n\n');
  }
}

function startMockModelServer(port, state, label) {
  const server = createServer(async (req, res) => {
    let raw = '';
    for await (const chunk of req) raw += chunk;
    state.calls.push({ at: Date.now(), url: req.url, label });

    if (req.url?.includes('/chat/completions')) {
      const input = JSON.parse(raw);
      const msgs = input.messages ?? [];
      const sys = msgs[0]?.content ?? '';
      const lastUser = [...msgs].reverse().find(m => m.role === 'user')?.content ?? '';
      const obs = msgs.filter(m => m.role === 'tool').map(m => JSON.parse(m.content));

      const nextAction = state.queue.length ? state.queue.shift() : state.mode;
      if (nextAction === '429') {
        res.writeHead(429, { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: { message: 'Rate limited', type: 'rate_limit_error' } }));
      }
      if (nextAction === '503' || nextAction === '502') {
        res.writeHead(Number(nextAction), { 'Content-Type': 'application/json' });
        return res.end(JSON.stringify({ error: { message: 'Upstream error ' + nextAction, type: 'server_error' } }));
      }
      if (nextAction === 'partial_fail') {
        res.writeHead(200, { 'Content-Type': 'text/event-stream' });
        res.write('data: ' + JSON.stringify({
          id: 'partial', object: 'chat.completion.chunk', created: 1, model: input.model,
          choices: [{ index: 0, delta: { role: 'assistant', content: '部分可见流式内容。' }, finish_reason: null }],
        }) + '\n\n');
        await sleep(30);
        res.destroy();
        return;
      }

      const useUsage = input.stream_options?.include_usage === true;
      if (!input.stream) {
        res.setHeader('Content-Type', 'application/json');
        return res.end(JSON.stringify({
          id: 'gov-sync-' + randomUUID().slice(0, 6),
          object: 'chat.completion',
          created: 1,
          model: input.model,
          choices: [{ index: 0, message: { role: 'assistant', content: 'OK' }, finish_reason: 'stop' }],
          usage: { prompt_tokens: 10, completion_tokens: 2, total_tokens: 12 },
        }));
      }
      if (lastUser === 'Reply with OK only.') {
        return writeSse(res, input.model, { text: 'OK', usage: useUsage });
      }
      if (sys.includes('以当前检索片段作为企业流程和事实的依据')) {
        return writeSse(res, input.model, { text: `[${label}] 公司VPN动态验证码有效期为 30 秒。`, usage: useUsage });
      }
      if (sys.includes('你是ITPilot企业IT智能服务台的中文助手')) {
        return writeSse(res, input.model, { text: `[${label}] 你好，我是ITPilot智能服务台，可以协助排查故障、查询知识库及处理工单。`, usage: useUsage });
      }
      if (sys.includes('你是ITPilot，企业内部IT服务台的中文智能助手')) {
        if (!obs.length && lastUser.includes('IT-')) {
          const m = lastUser.match(/IT-0*(\d+)/);
          return writeSse(res, input.model, { toolCalls: [makeToolCall('get_ticket', { ticketId: m ? Number(m[1]) : 1 })], usage: useUsage });
        }
        if (obs.length && obs[0]?.result?.ticket) {
          const t = obs[0].result.ticket;
          return writeSse(res, input.model, { text: `[${label}] 工单 IT-${String(t.id).padStart(5, '0')} 状态为待处理（${t.status}）。`, usage: useUsage });
        }
        return writeSse(res, input.model, { text: `[${label}] 已处理。`, usage: useUsage });
      }
      if (sys.includes('主管智能体') && lastUser.includes('结构化调度决策')) {
        const st = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
        const done = (st.completedTasks ?? []).map(t => t.agentId);
        if (st.approvalStatus?.state === 'EXECUTED') {
          return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '汇总', nextNode: 'synthesize', goal: '汇总', parameters: {}, stopCondition: 'ok', reason: '审批已执行', useLastAgentAnswer: false, question: null }), usage: useUsage });
        }
        if (!done.includes('diagnostic_agent')) {
          return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '诊断', nextNode: 'diagnostic_agent', goal: '检查设备和VPN', parameters: {}, stopCondition: 'ok', reason: '先诊断', useLastAgentAnswer: false, question: null }), usage: useUsage });
        }
        if (!done.includes('knowledge_agent') && st.originalRequest.includes('手册')) {
          return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '手册', nextNode: 'knowledge_agent', goal: '查VPN手册', parameters: {}, stopCondition: 'ok', reason: '补查手册', useLastAgentAnswer: false, question: null }), usage: useUsage });
        }
        if (!done.includes('ticket_agent') && st.originalRequest.includes('工单')) {
          return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '建单', nextNode: 'ticket_agent', goal: '创建高优先级工单', parameters: { priority: 'HIGH' }, stopCondition: 'ok', reason: '建单升级', useLastAgentAnswer: false, question: null }), usage: useUsage });
        }
        return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '汇总', nextNode: 'synthesize', goal: '汇总', parameters: {}, stopCondition: 'ok', reason: '证据齐备', useLastAgentAnswer: false, question: null }), usage: useUsage });
      }
      if (sys.includes('【故障诊断专家】')) {
        if (!obs.length) {
          return writeSse(res, input.model, { toolCalls: [makeToolCall('mcp__get_device_info', { deviceId: 'DEV-0001' }), makeToolCall('mcp__check_network_status', {}), makeToolCall('mcp__check_vpn_status', {})], usage: useUsage });
        }
        return writeSse(res, input.model, { text: '故障现象：VPN连接异常\n已执行检查：设备、办公网、VPN\n相关证据：DEV-0001在线，VPN DEGRADED（模拟企业数据）\n可能原因：网关降级\n处理建议：查阅手册并建单\n未解决问题：VPN间歇失败\n是否需要人工介入：是', usage: useUsage });
      }
      if (sys.includes('【知识库专家】')) {
        if (!obs.length) return writeSse(res, input.model, { toolCalls: [makeToolCall('search_knowledge', { query: 'VPN 处理' })], usage: useUsage });
        return writeSse(res, input.model, { text: '公司VPN手册指出验证码30秒有效，服务端DEGRADED需创建高优先级工单。', usage: useUsage });
      }
      if (sys.includes('【工单管理专家】')) {
        if (!obs.length) {
          return writeSse(res, input.model, { toolCalls: [makeToolCall('create_ticket', { title: 'GOV-QA-' + randomUUID().slice(0, 6), description: '模拟VPN DEGRADED', priority: 'HIGH' })], usage: useUsage });
        }
        return writeSse(res, input.model, { text: '工单待确认。', usage: useUsage });
      }
      const syn = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
      return writeSse(res, input.model, { text: `[${label}] 协同完成：${syn.ticketInfo?.ticketNumber ? '工单 ' + syn.ticketInfo.ticketNumber + ' 状态为待处理（PENDING）；' : ''}诊断来自模拟企业数据，已核查VPN手册。`, usage: useUsage });
    }
    res.writeHead(404).end('{}');
  });
  return new Promise(resolve => server.listen(port, '127.0.0.1', () => resolve(server)));
}

async function runFixture() {
  const primaryState = { mode: 'ok', queue: [], calls: [] };
  const backupState = { mode: 'ok', queue: [], calls: [] };
  const primarySrv = await startMockModelServer(28681, primaryState, 'PRIMARY');
  const backupSrv = await startMockModelServer(28684, backupState, 'BACKUP');

  try {
    // Seed ticket & KB if needed
    const ticket = await api('/tickets', 'POST', { title: 'GOV-Seed-' + randomUUID().slice(0, 6), description: 'seed', priority: 'NORMAL' }, 201);
    const kbs = await api('/knowledge');
    if (!kbs.length) {
      const kb = await api('/knowledge', 'POST', {
        name: 'Gov-QA-KB', description: 'QA KB', chunkSize: 400, chunkOverlap: 40,
        strategy: { vector: false, keyword: true, rrf: false, rerank: false, rewrite: false, candidates: 10, topK: 5, rrfK: 60, minSimilarity: 0.2 },
      }, 201);
      const form = new FormData();
      form.set('file', new Blob(['# VPN 手册\n动态验证码有效期为 30 秒。VPN DEGRADED 需提交高优先级工单。']), 'vpn.md');
      const dr = await fetch(`${base}/knowledge/${kb.id}/documents`, { method: 'POST', body: form });
      assert.equal(dr.status, 201);
      const doc = (await dr.json()).data;
      for (let i = 0; i < 30; i++) {
        if ((await api(`/knowledge/${kb.id}/documents/${doc.id}`)).state === 'READY') break;
        await sleep(200);
      }
    }

    // 14. Multi-model CRUD + AES-GCM encrypted storage verification (plaintext secret never in DB or API)
    const secretPrimary = 'sk-qa-primary-secret-' + randomUUID().slice(0, 6);
    const secretBackup = 'sk-qa-backup-secret-' + randomUUID().slice(0, 6);
    await api('/ai/models/default-chat', 'PUT', {
      name: '主模型-Mock', provider: 'Local-Primary', baseUrl: 'http://127.0.0.1:28681/v1',
      modelName: 'agent-fixture', apiKey: secretPrimary, temperature: 0.2, maxTokens: 1024, contextWindow: 16384,
      streamUsage: false, supportsFunctionCalling: true, supportsSse: true, supportsStructuredOutput: true,
      priority: 1, enabled: true, isDefault: true,
    });
    const backupModel = await api('/ai/models', 'POST', {
      id: 'backup-chat', name: '备用模型-Mock', provider: 'Local-Backup', baseUrl: 'http://127.0.0.1:28684/v1',
      modelName: 'backup-fixture', apiKey: secretBackup, temperature: 0.2, maxTokens: 1024, contextWindow: 16384,
      streamUsage: true, supportsFunctionCalling: true, supportsSse: true, supportsStructuredOutput: true,
      priority: 2, enabled: true, isDefault: false,
    }, 201);
    const listedModels = await api('/ai/models');
    assert.equal(JSON.stringify(listedModels).includes(secretPrimary), false, 'Plaintext primary key leaked in API response');
    assert.equal(JSON.stringify(listedModels).includes(secretBackup), false, 'Plaintext backup key leaked in API response');

    const db = new Client({ host: '127.0.0.1', port: pgPort, user: 'itpilot', database: 'itpilot' });
    await db.connect();
    const dbRows = await db.query('SELECT id, encrypted_key FROM ai_chat_model');
    for (const row of dbRows.rows) {
      assert.ok(row.encrypted_key && row.encrypted_key.length > 20);
      assert.ok(!row.encrypted_key.includes('sk-qa-'), 'Plaintext key found in DB');
    }
    await db.end();
    console.log('PASS Gov-14: Encrypted API key storage verified (zero plaintext in API & PostgreSQL)');

    // Test independent connectivity endpoints
    assert.equal((await api('/ai/models/default-chat/test', 'POST')).connected, true);
    assert.equal((await api('/ai/models/backup-chat/test', 'POST')).connected, true);

    // Assign primary + fallback for all roles
    const rules = (await api('/ai/models/routing')).map(r => ({
      role: r.role, primaryModelId: 'default-chat', fallbackModelId: 'backup-chat',
    }));
    await api('/ai/models/routing', 'PUT', rules);

    // 1. AUTO -> KNOWLEDGE_RAG (no backup needed, actual tokens null when streamUsage=false)
    const cKb = await createChat();
    const sKb = await streamTurn(cKb.id, { text: '公司VPN动态验证码的有效期是多少秒？请依据公司知识库直接回答。', mode: 'AUTO' });
    assert.equal(sKb.done?.at(-1)?.state, 'COMPLETE');
    assert.match(sKb.deltaText, /30\s*秒/);
    const dKb = await detail(cKb.id);
    assert.equal(dKb.agents.at(-1).run.executionMode, 'KNOWLEDGE_RAG');
    assert.equal(dKb.agents.at(-1).run.requestedMode, 'AUTO');
    assert.equal(dKb.messages.at(-1).usage?.totalTokens ?? null, null, 'streamUsage=false must keep actual tokens null');
    console.log('PASS Gov-1: AUTO -> KNOWLEDGE_RAG + strict null actual tokens when streamUsage=false');

    // 2. AUTO -> SINGLE_AGENT low-cost ticket query
    const cTkt = await createChat();
    const sTkt = await streamTurn(cTkt.id, { text: `请查询工单 IT-${String(ticket.id).padStart(5, '0')} 的当前业务状态。`, mode: 'AUTO' });
    assert.equal(sTkt.done?.at(-1)?.state, 'COMPLETE');
    assert.match(sTkt.deltaText, /待处理/);
    const dTkt = await detail(cTkt.id);
    assert.equal(dTkt.agents.at(-1).run.executionMode, 'SINGLE_AGENT');
    console.log('PASS Gov-2: AUTO -> SINGLE_AGENT low-cost ticket path');

    // 3 + 5. AUTO -> MULTI_AGENT (full 3-agent cross-collaboration with manual requirement)
    const cMa = await createChat();
    const sMa = await streamTurn(cMa.id, { text: '我的电脑DEV-0001 VPN连接不上，帮我检查设备、网络和VPN服务状态，再查一下公司的处理手册。如果不能解决，就帮我创建高优先级工单。', mode: 'AUTO' });
    assert.equal(sMa.done?.at(-1)?.state, 'COMPLETE');
    const dMaWait = await detail(cMa.id);
    const runMa = dMaWait.agents.at(-1).run;
    assert.equal(runMa.executionMode, 'MULTI_AGENT');
    assert.deepEqual(runMa.stateSnapshot.completedTasks.map(t => t.agentId), ['diagnostic_agent', 'knowledge_agent', 'ticket_agent']);
    console.log('PASS Gov-3/5: AUTO -> MULTI_AGENT executed all 3 required specialists');

    // 12 + 13. Primary fails with 503 during resume after approval -> backup takes over cleanly with 0 duplicate ticket creation
    const beforeTickets = (await api('/tickets')).length;
    const pendingApp = dMaWait.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
    const decided = await api(`${chat}/${cMa.id}/tools/${pendingApp.id}/decision`, 'POST', { approve: true });
    assert.equal(decided.state, 'EXECUTED');
    assert.equal((await api('/tickets')).length, beforeTickets + 1);
    // Keep the outage active for the whole resume, independent of the configured retry count.
    primaryState.mode = '503';
    const resMa = await streamTurn(cMa.id, {}, { pathSuffix: `/agents/${runMa.id}/resume` })
      .finally(() => { primaryState.mode = 'ok'; });
    assert.equal(resMa.done?.at(-1)?.state, 'COMPLETE');
    assert.match(resMa.deltaText, /\[BACKUP\]/);
    const dMaDone = await detail(cMa.id);
    assert.equal(dMaDone.tools.filter(t => t.name === 'create_ticket').length, 1);
    assert.equal((await api('/tickets')).length, beforeTickets + 1, 'Ticket write must NEVER duplicate on model fallback');
    assert.ok(dMaDone.agents.at(-1).run.fallbackCount >= 1);
    console.log('PASS Gov-12/13: Approval + resume model fallback succeeded with exactly 1 ticket created');

    // 7 + 8 + 9: Check 429 retry recovery AND Resilience4j CLOSED -> OPEN -> HALF_OPEN -> CLOSED!
    await api('/ai/models/default-chat/reset-circuit', 'POST');
    primaryState.queue = ['429']; // First fails 429, retry succeeds on primary!
    const c429 = await createChat();
    const s429 = await streamTurn(c429.id, { text: '你好', mode: 'AUTO' });
    assert.equal(s429.done?.at(-1)?.state, 'COMPLETE');
    assert.match(s429.deltaText, /\[PRIMARY\]/);
    const d429 = await detail(c429.id);
    assert.equal(d429.agents.at(-1).run.retryCount, 1);
    console.log('PASS Gov-7a: 429 rate-limit backoff retry recovered on primary');

    // Disable backup to test single-model failure + OPEN -> wait -> HALF_OPEN -> CLOSED transition clearly
    await api(`/ai/models/${backupModel.id}`, 'PUT', {
      name: '备用模型-Mock', provider: 'Local-Backup', baseUrl: 'http://127.0.0.1:28684/v1',
      modelName: 'backup-fixture', temperature: 0.2, maxTokens: 1024, contextWindow: 16384,
      streamUsage: true, supportsFunctionCalling: true, supportsSse: true, supportsStructuredOutput: true,
      priority: 2, enabled: false, isDefault: false,
    });
    primaryState.mode = '502';
    primaryState.queue = [];
    const cTrip = await createChat();
    const sTrip = await streamTurn(cTrip.id, { text: '你好', mode: 'AUTO' });
    assert.equal(sTrip.error?.at(-1)?.failureKind, 'MODEL_SERVICE_ERROR');
    let obs = await api('/ai/models/observability?limit=30');
    let primaryMetric = obs.models.find(m => m.modelId === 'default-chat');
    assert.equal(primaryMetric.circuitState, 'OPEN', 'Circuit should transition CLOSED -> OPEN after 502 failures');
    assert.equal(primaryMetric.healthStatus, 'UNHEALTHY');

    // While OPEN with no backup enabled, immediate call must be blocked as MODEL_CIRCUIT_OPEN without hitting mock HTTP server
    const callsWhileOpenBefore = primaryState.calls.length;
    const cBlocked = await createChat();
    const sBlocked = await streamTurn(cBlocked.id, { text: '你好', mode: 'AUTO' });
    assert.equal(sBlocked.error?.at(-1)?.failureKind, 'MODEL_CIRCUIT_OPEN');
    assert.equal(primaryState.calls.length, callsWhileOpenBefore, 'OPEN circuit must short-circuit HTTP calls');

    // Re-enable backup while primary is still OPEN -> requests skip primary and succeed via backup!
    await api(`/ai/models/${backupModel.id}`, 'PUT', {
      name: '备用模型-Mock', provider: 'Local-Backup', baseUrl: 'http://127.0.0.1:28684/v1',
      modelName: 'backup-fixture', temperature: 0.2, maxTokens: 1024, contextWindow: 16384,
      streamUsage: true, supportsFunctionCalling: true, supportsSse: true, supportsStructuredOutput: true,
      priority: 2, enabled: true, isDefault: false,
    });
    const cBypass = await createChat();
    const sBypass = await streamTurn(cBypass.id, { text: '你好', mode: 'AUTO' });
    assert.equal(sBypass.done?.at(-1)?.state, 'COMPLETE');
    assert.match(sBypass.deltaText, /\[BACKUP\]/);

    // Wait past waitOpenMs (1500ms) -> HALF_OPEN -> restore primary=ok -> probe succeeds -> CLOSED!
    primaryState.mode = 'ok';
    await sleep(1700);
    obs = await api('/ai/models/observability?limit=30');
    assert.equal(obs.models.find(m => m.modelId === 'default-chat').circuitState, 'HALF_OPEN');

    const cRecover = await createChat();
    const sRecover = await streamTurn(cRecover.id, { text: '你好', mode: 'AUTO' });
    assert.equal(sRecover.done?.at(-1)?.state, 'COMPLETE');
    assert.match(sRecover.deltaText, /\[PRIMARY\]/);
    obs = await api('/ai/models/observability?limit=30');
    assert.equal(obs.models.find(m => m.modelId === 'default-chat').circuitState, 'CLOSED');
    console.log('PASS Gov-7b/8/9: Resilience4j CLOSED -> OPEN -> fallback -> HALF_OPEN -> CLOSED recovery verified');

    // 11. Partial SSE stream failure MUST NOT duplicate visible output or fail over after visible text
    primaryState.queue = ['partial_fail'];
    const cSse = await createChat();
    const sSse = await streamTurn(cSse.id, { text: '你好', mode: 'AUTO' });
    assert.equal((sSse.deltaText.match(/部分可见流式内容/g) ?? []).length, 1, 'SSE partial output must never duplicate on failure');
    assert.equal(sSse.done?.at(-1)?.state, 'FAILED');
    console.log('PASS Gov-11: Partial SSE failure did not duplicate visible output or switch model mid-stream');

    // 10. Delete backup model -> single-model operation continues cleanly
    await api(`/ai/models/${backupModel.id}`, 'DELETE', undefined, 204);
    const cSingleOnly = await createChat();
    const sSingleOnly = await streamTurn(cSingleOnly.id, { text: '公司VPN动态验证码的有效期是多少秒？', mode: 'AUTO' });
    assert.equal(sSingleOnly.done?.at(-1)?.state, 'COMPLETE');
    assert.match(sSingleOnly.deltaText, /30\s*秒/);
    console.log('PASS Gov-10: Single-model operation verified after removing backup model');
  } finally {
    primarySrv.closeAllConnections();
    backupSrv.closeAllConnections();
    await Promise.all([
      new Promise(r => primarySrv.close(r)),
      new Promise(r => backupSrv.close(r)),
    ]);
  }
}

async function runLive() {
  const models = await api('/ai/models');
  assert.ok(models.length >= 1 && models.some(m => m.enabled && m.configured), 'Expected configured live Chat model');
  const routing = await api('/ai/models/routing');
  assert.equal(routing.length, 8);
  const testRes = await api(`/ai/models/${models[0].id}/test`, 'POST');
  assert.equal(testRes.connected, true);
  console.log(`LIVE PASS ModelGovernance: default=${testRes.modelName} (${testRes.provider}), latency=${testRes.latencyMs}ms`);

  // 1. AUTO -> DIRECT_CHAT casual greeting
  const cDirect = await createChat();
  const sDirect = await streamTurn(cDirect.id, { text: '你好，请用一句话简短打个招呼。', mode: 'AUTO' });
  assert.equal(sDirect.done?.at(-1)?.state, 'COMPLETE', sDirect.error?.at(-1)?.message);
  const dDirect = await detail(cDirect.id);
  assert.equal(dDirect.agents.at(-1).run.executionMode, 'DIRECT_CHAT');
  console.log(`LIVE PASS Gov-Direct: conv=${cDirect.id} mode=DIRECT_CHAT ttft=${dDirect.agents.at(-1).run.firstTokenMs}ms`);

  // 2. AUTO -> KNOWLEDGE_RAG
  const cKb = await createChat();
  const sKb = await streamTurn(cKb.id, { text: '公司VPN动态验证码的有效期是多少秒？请依据公司知识库直接回答。', mode: 'AUTO' });
  assert.equal(sKb.done?.at(-1)?.state, 'COMPLETE', sKb.error?.at(-1)?.message);
  assert.match(sKb.deltaText, /30\s*秒|三十秒/);
  const dKb = await detail(cKb.id);
  assert.equal(dKb.agents.at(-1).run.executionMode, 'KNOWLEDGE_RAG');
  assert.ok(dKb.retrievals.some(r => r.trace.sources.some(s => s.documentName === 'vpn.md')));
  console.log(`LIVE PASS Gov-1 (AUTO->RAG): conv=${cKb.id} ttft=${dKb.agents.at(-1).run.firstTokenMs}ms`);

  // 3. AUTO -> SINGLE_AGENT low-cost ticket query
  const cTkt = await createChat();
  const sTkt = await streamTurn(cTkt.id, { text: '请帮我查询工单 IT-00007 的当前业务状态和标题。', mode: 'AUTO' });
  assert.equal(sTkt.done?.at(-1)?.state, 'COMPLETE', sTkt.error?.at(-1)?.message);
  assert.match(sTkt.deltaText, /待处理|PENDING/);
  const dTkt = await detail(cTkt.id);
  assert.equal(dTkt.agents.at(-1).run.executionMode, 'SINGLE_AGENT');
  console.log(`LIVE PASS Gov-2 (AUTO->Ticket): conv=${cTkt.id} elapsed=${dTkt.agents.at(-1).run.elapsedMs}ms`);

  // 4 + 5 + 12 + 13. AUTO -> MULTI_AGENT strict 3-specialist collaboration
  const titleTag = 'GOV-3Agent-' + randomUUID().slice(0, 6);
  const beforeTickets = (await api('/tickets')).length;
  const c3 = await createChat();
  const s3 = await streamTurn(c3.id, {
    text: `我的电脑DEV-0001 VPN连接不上，帮我检查设备、网络和VPN服务状态，再查一下公司的处理手册。如果不能解决，就帮我创建高优先级工单，工单标题包含「${titleTag}」。`,
    mode: 'AUTO',
  });
  assert.equal(s3.done?.at(-1)?.state, 'COMPLETE', s3.error?.at(-1)?.message);
  const d3Wait = await detail(c3.id);
  const run3 = d3Wait.agents.at(-1).run;
  assert.equal(run3.executionMode, 'MULTI_AGENT');
  assert.equal(run3.state, 'WAITING_APPROVAL', 'Expected WAITING_APPROVAL, got ' + run3.state);
  const specialists = run3.stateSnapshot.completedTasks.map(t => t.agentId);
  assert.ok(specialists.includes('diagnostic_agent'), 'Missing diagnostic_agent: ' + specialists.join(','));
  assert.ok(specialists.includes('knowledge_agent'), 'Missing user-requested knowledge_agent: ' + specialists.join(','));
  assert.ok(specialists.includes('ticket_agent'), 'Missing ticket_agent: ' + specialists.join(','));
  assert.ok(d3Wait.tools.some(t => t.name === 'search_knowledge' && t.state === 'EXECUTED'), 'Expected search_knowledge execution');
  assert.ok(d3Wait.tools.some(t => t.name.startsWith('mcp__') && t.state === 'EXECUTED'), 'Expected MCP execution');
  assert.ok(d3Wait.retrievals.some(r => r.trace.sources.some(s => s.documentName === 'vpn.md')), 'Expected vpn.md citation');

  const app = d3Wait.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
  assert.ok(app, 'Expected PENDING create_ticket');
  assert.equal((await api('/tickets')).length, beforeTickets);
  const approved = await api(`${chat}/${c3.id}/tools/${app.id}/decision`, 'POST', { approve: true });
  assert.equal(approved.state, 'EXECUTED');
  assert.equal((await api('/tickets')).length, beforeTickets + 1);

  const res3 = await streamTurn(c3.id, {}, { pathSuffix: `/agents/${run3.id}/resume` });
  assert.equal(res3.done?.at(-1)?.state, 'COMPLETE', res3.error?.at(-1)?.message);
  const ticketNo = 'IT-' + String(approved.result.id).padStart(5, '0');
  assert.ok(res3.deltaText.includes(ticketNo), 'Final answer missing ' + ticketNo);
  const d3Done = await detail(c3.id);
  assert.equal(d3Done.agents.at(-1).run.state, 'COMPLETED');
  assert.equal(d3Done.tools.filter(t => t.name === 'create_ticket').length, 1);

  // 15. MCP status + Observability report check
  const mcpOverview = await api('/mcp');
  assert.equal(mcpOverview.server?.state, 'CONNECTED');
  const obs = await api('/ai/models/observability?limit=30');
  assert.ok(obs.summary.totalCalls >= 4);
  console.log(`LIVE PASS 3-Agent Collaboration: conv=${c3.id} ticket=${ticketNo} path=${specialists.join('->')} elapsed=${d3Done.agents.at(-1).run.elapsedMs}ms`);
}

if (mode === '--fixture') await runFixture();
else if (mode === '--live') await runLive();
else throw new Error('Usage: node scripts/verify-governance.mjs [--fixture|--live] [baseUrl] [pgPort]');
