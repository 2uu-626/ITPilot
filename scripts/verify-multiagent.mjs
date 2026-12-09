import assert from 'node:assert/strict';
import { randomUUID } from 'node:crypto';
import { readFile, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { setTimeout as sleep } from 'node:timers/promises';

const args = process.argv.slice(2);
const mode = args[0] ?? '--fixture';
const base = (args[1] ?? (mode === '--live' ? 'http://127.0.0.1:18573/api' : 'http://127.0.0.1:28580/api')).replace(/\/$/, '');
const receiptPath = args[2];
const chat = '/chat/conversations';

async function api(path, method = 'GET', body, expected = 200) {
  const response = await fetch(base + path, {
    method,
    headers: { 'Content-Type': 'application/json' },
    body: body === undefined ? undefined : JSON.stringify(body),
    signal: AbortSignal.timeout(20000),
  });
  assert.equal(response.status, expected, `${method} ${path} expected HTTP ${expected}, got ${response.status}: ${await response.clone().text()}`);
  if (expected === 202 || expected === 204) return undefined;
  return (await response.json()).data;
}

const createChat = () => api(chat, 'POST', undefined, 201);
const detail = id => api(`${chat}/${id}`);

async function streamTurn(conversationId, body, { pathSuffix = '/messages', onStart, timeoutMs = 430000 } = {}) {
  const requestId = randomUUID();
  const response = await fetch(`${base}${chat}/${conversationId}${pathSuffix}`, {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream' },
    body: JSON.stringify({ requestId, ...body }),
    signal: AbortSignal.timeout(timeoutMs),
  });
  assert.equal(response.status, 200);
  assert.match(response.headers.get('content-type') ?? '', /text\/event-stream/);
  let pending = '';
  const events = { deltaText: '' };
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
      if (name === 'delta') events.deltaText += parsed.text ?? '';
      if (name === 'start' && onStart) await onStart(requestId);
    }
  }
  return events;
}

function makeToolCall(name, argsObj) {
  return {
    id: 'call_' + randomUUID().slice(0, 8),
    type: 'function',
    function: { name, arguments: typeof argsObj === 'string' ? argsObj : JSON.stringify(argsObj) },
  };
}

function writeSse(res, modelName, { text, toolCalls }) {
  const chunk = (delta, finish_reason) => 'data: ' + JSON.stringify({
    id: 'cmpl-' + randomUUID().slice(0, 8),
    object: 'chat.completion.chunk',
    created: 1,
    model: modelName,
    choices: [{ index: 0, delta, finish_reason }],
  }) + '\n\n';
  res.setHeader('content-type', 'text/event-stream');
  if (toolCalls?.length) {
    res.write(chunk({ role: 'assistant', tool_calls: toolCalls.map((c, index) => ({ ...c, index })) }, null));
    res.end(chunk({}, 'tool_calls') + 'data: [DONE]\n\n');
  } else {
    res.write(chunk({ role: 'assistant', content: text ?? '' }, null));
    res.end(chunk({}, 'stop') + 'data: [DONE]\n\n');
  }
}

async function runFixture() {
  const modelView = await api('/ai/model');
  assert.equal(modelView.model, 'agent-fixture', 'Fixture mode requires isolated QA backend configured with agent-fixture');
  const agentsOverview = await api('/chat/agents');
  assert.equal(agentsOverview.agents.length, 3);
  assert.match(agentsOverview.mermaid, /supervisor_node/);

  // Ensure a KB exists with VPN handbook content for RAG + KnowledgeAgent tests
  const kbs = await api('/knowledge');
  let kb = kbs.find(item => item.name === 'MultiAgent-QA-KB');
  if (!kb) {
    kb = await api('/knowledge', 'POST', {
      name: 'MultiAgent-QA-KB',
      description: 'QA fixture KB',
      chunkSize: 400,
      chunkOverlap: 40,
      strategy: { vector: false, keyword: true, rrf: false, rerank: false, rewrite: false, candidates: 10, topK: 5, rrfK: 60, minSimilarity: 0.2 },
    }, 201);
    const form = new FormData();
    form.set('file', new Blob(['# VPN 操作手册\n## 多因素认证\n公司VPN动态验证码有效期为 30 秒，超时需重新获取。\n## VPN降级升级\n若检查发现VPN服务状态为DEGRADED（如INC-0101），请收集设备信息并创建高优先级IT工单。']), 'vpn.md');
    const docResp = await fetch(`${base}/knowledge/${kb.id}/documents`, { method: 'POST', body: form });
    assert.equal(docResp.status, 201);
    const doc = (await docResp.json()).data;
    for (let i = 0; i < 30; i++) {
      const check = await api(`/knowledge/${kb.id}/documents/${doc.id}`);
      if (check.state === 'READY') break;
      await sleep(200);
    }
  }

  // Create a PENDING ticket to test Scenario 2
  const pendingTitle = 'MA-QA-Pending-' + randomUUID().slice(0, 6);
  const pendingTicket = await api('/tickets', 'POST', { title: pendingTitle, description: 'Pending check', priority: 'NORMAL' }, 201);
  assert.equal(pendingTicket.status, 'PENDING');

  const modelBehavior = { mode: 'normal' };
  const modelServer = createServer(async (req, res) => {
    try {
      if (modelBehavior.mode === 'hang') {
        await sleep(5000);
        return res.end();
      }
      let raw = '';
      for await (const chunk of req) raw += chunk;
      const input = JSON.parse(raw);
      assert.equal(req.url, '/v1/chat/completions');
      const msgs = input.messages ?? [];
      const sys = msgs[0]?.content ?? '';
      const lastUser = [...msgs].reverse().find(m => m.role === 'user')?.content ?? '';
      const toolObs = msgs.filter(m => m.role === 'tool').map(m => JSON.parse(m.content));
      const toolNames = (input.tools ?? []).map(t => t.function?.name);

      // Single-Agent baseline test
      if (sys.includes('你是ITPilot，企业内部IT服务台的中文智能助手')) {
        assert.ok(toolNames.includes('create_ticket') && toolNames.includes('get_ticket'));
        if (lastUser.includes('单智能体查单') && !toolObs.length) {
          return writeSse(res, input.model, { toolCalls: [makeToolCall('get_ticket', { ticketId: pendingTicket.id })] });
        }
        return writeSse(res, input.model, { text: `单智能体基线完成：工单 IT-${String(pendingTicket.id).padStart(5, '0')} 状态为待处理（PENDING）。` });
      }

      // Knowledge-RAG pure mode
      if (sys.includes('以当前检索片段作为企业流程和事实的依据')) {
        assert.equal(toolNames.length, 0);
        return writeSse(res, input.model, { text: '纯RAG模式回答：公司VPN动态验证码有效期为 30 秒。' });
      }

      // Supervisor routing
      if (sys.includes('主管智能体') && lastUser.includes('结构化调度决策')) {
        const stateObj = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
        const reqText = stateObj.originalRequest ?? '';
        const doneAgents = (stateObj.completedTasks ?? []).map(t => t.agentId);

        if (reqText.includes('[LOOP_TEST]')) {
          return writeSse(res, input.model, { text: JSON.stringify({
            complexity: 'SIMPLE', intent: '循环测试', nextNode: 'knowledge_agent',
            goal: '重复查VPN', parameters: {}, stopCondition: 'done', reason: '故意重复调度', useLastAgentAnswer: false, question: null,
          }) });
        }

        if (reqText.includes('[SUPPLEMENT_TEST]')) {
          if (!(stateObj.supplementalInputs ?? []).length) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'MEDIUM', intent: '诊断缺参', nextNode: 'diagnostic_agent',
              goal: '检查设备状态（缺设备号时向用户提问）', parameters: {}, stopCondition: '取得设备状态', reason: '先尝试诊断', useLastAgentAnswer: false, question: null,
            }) });
          }
          if (!doneAgents.includes('diagnostic_agent')) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'MEDIUM', intent: '诊断', nextNode: 'diagnostic_agent',
              goal: '使用补充设备号查询状态', parameters: { deviceId: stateObj.supplementalInputs[0] }, stopCondition: '完成', reason: '用户已补充设备号', useLastAgentAnswer: true, question: null,
            }) });
          }
          return writeSse(res, input.model, { text: JSON.stringify({
            complexity: 'MEDIUM', intent: '汇总', nextNode: 'synthesize',
            goal: '汇总', parameters: {}, stopCondition: '完成', reason: '补充信息后诊断完成', useLastAgentAnswer: true, question: null,
          }) });
        }

        if (reqText.includes('[WAIT_EXCLUSION_TEST]') || reqText.includes('[CROSS_TEST]') || reqText.includes('[REJECT_TEST]')) {
          if (stateObj.approvalStatus?.state === 'EXECUTED') {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'COMPLEX', intent: '汇报结果', nextNode: 'synthesize',
              goal: '汇总诊断、手册及已创建工单', parameters: {}, stopCondition: '完成', reason: '审批已执行', useLastAgentAnswer: false, question: null,
            }) });
          }
          if (!doneAgents.includes('diagnostic_agent')) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'COMPLEX', intent: '故障诊断', nextNode: 'diagnostic_agent',
              goal: '检查DEV-0001设备、办公网和VPN服务状态', parameters: { deviceId: 'DEV-0001' }, stopCondition: '拿到MCP状态', reason: '先采集诊断数据', useLastAgentAnswer: false, question: null,
            }) });
          }
          if (!doneAgents.includes('knowledge_agent')) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'COMPLEX', intent: '查手册', nextNode: 'knowledge_agent',
              goal: '检索VPN故障与升级手册', parameters: {}, stopCondition: '获取手册建议', reason: '查询公司手册', useLastAgentAnswer: false, question: null,
            }) });
          }
          if (!doneAgents.includes('ticket_agent')) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'COMPLEX', intent: '建单', nextNode: 'ticket_agent',
              goal: '创建高优先级VPN故障工单', parameters: { priority: 'HIGH' }, stopCondition: '提交待审批工单', reason: 'VPN降级需要人工介入建单', useLastAgentAnswer: false, question: null,
            }) });
          }
        }

        if (reqText.includes('[SCENARIO1_KB]') || reqText.includes('[PERM_KB]') || reqText.includes('[MAX_ROUNDS_TEST]')) {
          if (!doneAgents.includes('knowledge_agent')) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'SIMPLE', intent: '知识问答', nextNode: 'knowledge_agent',
              goal: '查询VPN验证码有效期', parameters: {}, stopCondition: '查出时长', reason: '仅需查询知识库', useLastAgentAnswer: true, question: null,
            }) });
          }
          return writeSse(res, input.model, { text: JSON.stringify({
            complexity: 'SIMPLE', intent: '汇总', nextNode: 'synthesize',
            goal: '汇总', parameters: {}, stopCondition: '完成', reason: '知识库专家已答复', useLastAgentAnswer: true, question: null,
          }) });
        }

        if (reqText.includes('[SCENARIO2_TICKET]')) {
          if (!doneAgents.includes('ticket_agent')) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'SIMPLE', intent: '工单查询', nextNode: 'ticket_agent',
              goal: '查询工单 ' + pendingTicket.id, parameters: { ticketId: pendingTicket.id }, stopCondition: '获得状态', reason: '仅需查询工单', useLastAgentAnswer: true, question: null,
            }) });
          }
          return writeSse(res, input.model, { text: JSON.stringify({
            complexity: 'SIMPLE', intent: '汇总', nextNode: 'synthesize',
            goal: '汇总', parameters: {}, stopCondition: '完成', reason: '工单查询完成', useLastAgentAnswer: true, question: null,
          }) });
        }

        if (reqText.includes('[SCENARIO3_DIAG]') || reqText.includes('[PERM_DIAG]') || reqText.includes('[TOOL_TIMEOUT_TEST]') || reqText.includes('[MCP_DOWN_TEST]')) {
          if (!doneAgents.includes('diagnostic_agent')) {
            return writeSse(res, input.model, { text: JSON.stringify({
              complexity: 'MEDIUM', intent: '设备与VPN诊断', nextNode: 'diagnostic_agent',
              goal: '排查DEV-0001 VPN故障', parameters: { deviceId: 'DEV-0001' }, stopCondition: '诊断完成', reason: '排查设备与VPN', useLastAgentAnswer: true, question: null,
            }) });
          }
          return writeSse(res, input.model, { text: JSON.stringify({
            complexity: 'MEDIUM', intent: '汇总', nextNode: 'synthesize',
            goal: '汇总', parameters: {}, stopCondition: '完成', reason: '诊断完成', useLastAgentAnswer: true, question: null,
          }) });
        }

        return writeSse(res, input.model, { text: JSON.stringify({
          complexity: 'SIMPLE', intent: '直接汇总', nextNode: 'synthesize',
          goal: '汇总', parameters: {}, stopCondition: '完成', reason: '直接答复', useLastAgentAnswer: false, question: null,
        }) });
      }

      // Knowledge Agent
      if (sys.includes('【知识库专家】')) {
        assert.deepEqual(toolNames, ['search_knowledge']);
        if (lastUser.includes('[PERM_KB]') && !toolObs.length) {
          return writeSse(res, input.model, { toolCalls: [makeToolCall('create_ticket', { title: '非法建单', description: '不应执行', priority: 'HIGH' })] });
        }
        if (lastUser.includes('[MAX_ROUNDS_TEST]')) {
          return writeSse(res, input.model, { toolCalls: [makeToolCall('search_knowledge', { query: 'VPN round ' + toolObs.length })] });
        }
        if (!toolObs.length) {
          return writeSse(res, input.model, { toolCalls: [makeToolCall('search_knowledge', { query: 'VPN 验证码 有效期' })] });
        }
        if (toolObs[0]?.failureKind === 'TOOL_PERMISSION_DENIED') {
          return writeSse(res, input.model, { text: '权限校验拦截：知识库专家无权创建工单。' });
        }
        return writeSse(res, input.model, { text: '根据公司VPN手册，动态验证码有效期为 30 秒。' });
      }

      // Diagnostic Agent
      if (sys.includes('【故障诊断专家】')) {
        assert.ok(!toolNames.includes('create_ticket') && !toolNames.includes('update_ticket') && !toolNames.includes('get_ticket'));
        if (lastUser.includes('[PERM_DIAG]') && !toolObs.length) {
          return writeSse(res, input.model, { toolCalls: [makeToolCall('create_ticket', { title: '越权建单', description: '不应执行', priority: 'HIGH' })] });
        }
        if (lastUser.includes('[SUPPLEMENT_TEST]')) {
          if (!lastUser.includes('DEV-0001') && !toolObs.length) {
            return writeSse(res, input.model, { toolCalls: [makeToolCall('request_user_input', { question: '请提供您的设备编号（如 DEV-0001）。' })] });
          }
          if (!toolObs.length) {
            return writeSse(res, input.model, { toolCalls: [makeToolCall('mcp__get_device_info', { deviceId: 'DEV-0001' })] });
          }
          return writeSse(res, input.model, { text: '故障现象：VPN连接异常\n已执行检查：设备信息查询\n相关证据：DEV-0001 在线（模拟企业数据）\n可能原因：服务波动\n处理建议：继续监控\n未解决问题：无\n是否需要人工介入：否' });
        }
        if (!toolObs.length) {
          if (lastUser.includes('[MCP_DOWN_TEST]')) {
            return writeSse(res, input.model, { toolCalls: [makeToolCall('mcp__check_vpn_status', {})] });
          }
          return writeSse(res, input.model, { toolCalls: [
            makeToolCall('mcp__get_device_info', { deviceId: 'DEV-0001' }),
            makeToolCall('mcp__check_network_status', {}),
            makeToolCall('mcp__check_vpn_status', {}),
          ] });
        }
        if (toolObs[0]?.failureKind === 'TOOL_PERMISSION_DENIED') {
          return writeSse(res, input.model, { text: '诊断专家无权写入工单，权限已被后端拦截。' });
        }
        if (toolObs[0]?.state === 'FAILED') {
          return writeSse(res, input.model, { text: 'MCP诊断工具当前不可用（' + toolObs[0].message + '），已如实记录，数据来源为模拟企业环境。' });
        }
        return writeSse(res, input.model, { text: '故障现象：VPN连接失败\n已执行检查：设备信息、办公网状态、VPN服务状态\n相关证据：DEV-0001在线，办公网OPERATIONAL，VPN为DEGRADED（INC-0101）。以上均为模拟企业数据。\n可能原因：总部VPN网关会话容量不足（INC-0101）\n处理建议：暂缓重连并提交高优先级工单处理\n未解决问题：VPN间歇失败需网络管理员排查\n是否需要人工介入：是' });
      }

      // Ticket Agent
      if (sys.includes('【工单管理专家】')) {
        if (lastUser.includes('[SCENARIO2_TICKET]')) {
          if (!toolObs.length) {
            return writeSse(res, input.model, { toolCalls: [makeToolCall('get_ticket', { ticketId: pendingTicket.id })] });
          }
          return writeSse(res, input.model, { text: `工单 IT-${String(pendingTicket.id).padStart(5, '0')} 当前业务状态为待处理（PENDING）。` });
        }
        if (!toolObs.length) {
          const title = lastUser.includes('[REJECT_TEST]') ? 'MA-QA-Reject-' + randomUUID().slice(0, 6) : 'MA-QA-Cross-' + randomUUID().slice(0, 6);
          return writeSse(res, input.model, { toolCalls: [makeToolCall('create_ticket', {
            title,
            description: '关联模拟诊断(DEV-0001在线，VPN DEGRADED INC-0101)与VPN手册升级标准',
            priority: 'HIGH',
          })] });
        }
        return writeSse(res, input.model, { text: '工单待审批操作已提交。' });
      }

      // Supervisor synthesis
      const synState = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
      if (synState.ticketInfo?.ticketNumber) {
        return writeSse(res, input.model, { text: `已完成协同处理：模拟企业环境显示 DEV-0001 在线、VPN 为 DEGRADED（INC-0101），已结合知识库手册创建高优先级工单 ${synState.ticketInfo.ticketNumber}，当前工单业务状态为待处理（PENDING）。` });
      }
      return writeSse(res, input.model, { text: '汇总完成：诊断结果来自模拟企业环境数据。' });
    } catch (err) {
      console.error('Fixture model error:', err);
      res.writeHead(422).end('{}');
    }
  });

  await new Promise(resolve => modelServer.listen(28581, '127.0.0.1', resolve));
  try {
    // Scenario 1: Simple Knowledge Q&A
    const c1 = await createChat();
    const s1 = await streamTurn(c1.id, { text: '[SCENARIO1_KB] 公司VPN验证码有效期多久？', mode: 'MULTI_AGENT' });
    assert.equal(s1.done?.at(-1)?.state, 'COMPLETE');
    assert.match(s1.deltaText, /30\s*秒/);
    const d1 = await detail(c1.id);
    assert.deepEqual(d1.agents.at(-1).run.stateSnapshot.completedTasks.map(t => t.agentId), ['knowledge_agent']);
    assert.ok(d1.retrievals.length >= 1 && d1.retrievals[0].trace.sources.length >= 1);
    console.log('PASS Scenario 1 (Knowledge Q&A -> knowledge_agent only + 30s + citation)');

    // Scenario 2: Simple Ticket Query (PENDING -> 待处理)
    const c2 = await createChat();
    const s2 = await streamTurn(c2.id, { text: '[SCENARIO2_TICKET] 查询工单 IT-' + String(pendingTicket.id).padStart(5, '0'), mode: 'MULTI_AGENT' });
    assert.equal(s2.done?.at(-1)?.state, 'COMPLETE');
    assert.match(s2.deltaText, /待处理/);
    assert.doesNotMatch(s2.deltaText, /待确认/);
    const d2 = await detail(c2.id);
    assert.deepEqual(d2.agents.at(-1).run.stateSnapshot.completedTasks.map(t => t.agentId), ['ticket_agent']);
    assert.equal(d2.agents.at(-1).run.stateSnapshot.ticketInfo.statusLabel, '待处理');
    console.log('PASS Scenario 2 (Ticket query -> ticket_agent only + PENDING=待处理)');

    // Scenario 3: Device fault diagnosis
    const c3 = await createChat();
    const s3 = await streamTurn(c3.id, { text: '[SCENARIO3_DIAG] DEV-0001 连不上VPN请排查', mode: 'MULTI_AGENT' });
    assert.equal(s3.done?.at(-1)?.state, 'COMPLETE');
    assert.match(s3.deltaText, /模拟/);
    const d3 = await detail(c3.id);
    assert.deepEqual(d3.agents.at(-1).run.stateSnapshot.completedTasks.map(t => t.agentId), ['diagnostic_agent']);
    assert.ok(d3.agents.at(-1).run.stateSnapshot.diagnosis.needsHumanIntervention);
    console.log('PASS Scenario 3 (Diagnostic agent + MCP tools + simulated notice)');

    // Scenario 4a: Reject approval creates 0 tickets
    const ticketsBeforeReject = (await api('/tickets')).length;
    const c4a = await createChat();
    await streamTurn(c4a.id, { text: '[REJECT_TEST] 我的电脑VPN连接不上，帮我检查并创建工单', mode: 'MULTI_AGENT' });
    const d4aBefore = await detail(c4a.id);
    const rejApproval = d4aBefore.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
    assert.ok(rejApproval);
    const rejected = await api(`${chat}/${c4a.id}/tools/${rejApproval.id}/decision`, 'POST', { approve: false });
    assert.equal(rejected.state, 'CANCELLED');
    assert.equal((await detail(c4a.id)).agents.at(-1).run.state, 'CANCELLED');
    assert.equal((await api('/tickets')).length, ticketsBeforeReject);
    console.log('PASS Scenario 4a (Approval rejection -> CANCELLED, 0 tickets created)');

    // Scenario 4b: Full collaboration -> concurrent approve -> 1 ticket -> resume -> 409 on replay
    const c4b = await createChat();
    await streamTurn(c4b.id, { text: '[CROSS_TEST] 我的电脑VPN连接不上，检查设备网络VPN并查手册，不能解决创建高优先级工单', mode: 'MULTI_AGENT' });
    const d4bWait = await detail(c4b.id);
    const appTool = d4bWait.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
    const run4b = d4bWait.agents.at(-1).run;
    assert.equal(run4b.state, 'WAITING_APPROVAL');
    assert.equal((await api('/tickets')).length, ticketsBeforeReject);
    const [a1, a2] = await Promise.all([
      api(`${chat}/${c4b.id}/tools/${appTool.id}/decision`, 'POST', { approve: true }),
      api(`${chat}/${c4b.id}/tools/${appTool.id}/decision`, 'POST', { approve: true }),
    ]);
    assert.equal(a1.result.id, a2.result.id);
    assert.equal((await api('/tickets')).length, ticketsBeforeReject + 1);
    const resumed4b = await streamTurn(c4b.id, {}, { pathSuffix: `/agents/${run4b.id}/resume` });
    assert.equal(resumed4b.done?.at(-1)?.state, 'COMPLETE');
    const createdNo = 'IT-' + String(a1.result.id).padStart(5, '0');
    assert.ok(resumed4b.deltaText.includes(createdNo));
    assert.match(resumed4b.deltaText, /待处理/);
    const d4bDone = await detail(c4b.id);
    assert.equal(d4bDone.tools.filter(t => t.name === 'create_ticket').length, 1);
    assert.equal(d4bDone.agents.at(-1).run.state, 'COMPLETED');
    assert.ok(d4bDone.retrievals.length >= 1);
    await api(`${chat}/${c4b.id}/agents/${run4b.id}/resume`, 'POST', { requestId: randomUUID() }, 409);
    console.log('PASS Scenario 4b (Full cross-agent + idempotent concurrent approval + resume + replay blocked)');

    // Scenario 5: Supplemental input + Loop detection + Max rounds + Cancel + Model timeout + Model unavailable
    const cSup = await createChat();
    const sup1 = await streamTurn(cSup.id, { text: '[SUPPLEMENT_TEST] 帮我排查电脑故障', mode: 'MULTI_AGENT' });
    assert.equal((await detail(cSup.id)).agents.at(-1).run.state, 'WAITING_USER_INPUT');
    const sup2 = await streamTurn(cSup.id, { text: 'DEV-0001', mode: 'MULTI_AGENT' });
    assert.equal((await detail(cSup.id)).agents.at(-1).run.state, 'COMPLETED');
    assert.equal((await detail(cSup.id)).agents.at(-1).run.id, sup1.agent.at(-1).run.id);

    const cLoop = await createChat();
    const sLoop = await streamTurn(cLoop.id, { text: '[LOOP_TEST] 重复调度测试', mode: 'MULTI_AGENT' });
    assert.equal(sLoop.error?.at(-1)?.failureKind, 'AGENT_LOOP_DETECTED');
    assert.equal((await detail(cLoop.id)).agents.at(-1).run.failureKind, 'AGENT_LOOP_DETECTED');

    const cRounds = await createChat();
    const sRounds = await streamTurn(cRounds.id, { text: '[MAX_ROUNDS_TEST] 最大轮次测试', mode: 'MULTI_AGENT' });
    assert.equal(sRounds.error?.at(-1)?.failureKind, 'MAX_ROUNDS_EXCEEDED');

    modelBehavior.mode = 'hang';
    const cCancel = await createChat();
    await streamTurn(cCancel.id, { text: '主动取消测试', mode: 'MULTI_AGENT' }, {
      onStart: async reqId => {
        await sleep(120);
        await api(`${chat}/${cCancel.id}/turns/${reqId}/stop`, 'POST', undefined, 202);
      },
    });
    for (let i = 0; i < 20 && (await detail(cCancel.id)).agents.at(-1).run.state === 'RUNNING'; i++) await sleep(50);
    assert.equal((await detail(cCancel.id)).agents.at(-1).run.state, 'CANCELLED');

    // Model streaming timeout (short timeout backend or default)
    modelBehavior.mode = 'normal';
    const cTimeout = await createChat();
    // Create a pending approval & supplemental run to inspect across restart!
    const cWaitRestart = await createChat();
    await streamTurn(cWaitRestart.id, { text: '[CROSS_TEST] 重启恢复验证工单', mode: 'MULTI_AGENT' });
    const waitDetail = await detail(cWaitRestart.id);
    const waitApproval = waitDetail.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
    console.log('PASS Scenario 5 (Supplemental resume, AGENT_LOOP_DETECTED, MAX_ROUNDS_EXCEEDED, active CANCELLED)');

    // Scenario 6: Permission isolation + Single-Agent + Pure RAG regression
    const cPermKb = await createChat();
    await streamTurn(cPermKb.id, { text: '[PERM_KB] 测试知识库越权', mode: 'MULTI_AGENT' });
    const dPermKb = await detail(cPermKb.id);
    assert.ok(dPermKb.tools.some(t => t.name === 'create_ticket' && t.state === 'FAILED' && t.result?.failureKind === 'TOOL_PERMISSION_DENIED'));

    const cPermDiag = await createChat();
    await streamTurn(cPermDiag.id, { text: '[PERM_DIAG] 测试诊断越权', mode: 'MULTI_AGENT' });
    const dPermDiag = await detail(cPermDiag.id);
    assert.ok(dPermDiag.tools.some(t => t.name === 'create_ticket' && t.state === 'FAILED' && t.result?.failureKind === 'TOOL_PERMISSION_DENIED'));
    assert.equal((await api('/tickets')).length, ticketsBeforeReject + 1);

    const cSingle = await createChat();
    const sSingle = await streamTurn(cSingle.id, { text: '单智能体查单', mode: 'SINGLE_AGENT' });
    assert.equal(sSingle.done?.at(-1)?.state, 'COMPLETE');
    assert.match(sSingle.deltaText, /待处理/);
    assert.equal((await detail(cSingle.id)).agents.at(-1).run.executionMode, 'SINGLE_AGENT');

    const cRag = await createChat();
    const sRag = await streamTurn(cRag.id, { text: 'VPN验证码有效期', knowledgeId: kb.id, mode: 'KNOWLEDGE_RAG' });
    assert.equal(sRag.done?.at(-1)?.state, 'COMPLETE');
    assert.match(sRag.deltaText, /30\s*秒/);
    console.log('PASS Scenario 6 (Permission isolation TOOL_PERMISSION_DENIED, SINGLE_AGENT & KNOWLEDGE_RAG regression)');

    if (receiptPath) {
      await writeFile(receiptPath, JSON.stringify({
        completedChatId: c4b.id,
        completedRunId: run4b.id,
        createdTicketId: a1.result.id,
        waitingChatId: cWaitRestart.id,
        waitingRunId: waitDetail.agents.at(-1).run.id,
        waitingApprovalId: waitApproval.id,
      }));
    }
  } finally {
    modelServer.closeAllConnections();
    await new Promise(resolve => modelServer.close(resolve));
  }
}

async function runInspect() {
  assert.ok(receiptPath, 'Provide receipt path for --inspect');
  const receipt = JSON.parse(await readFile(receiptPath, 'utf8'));
  const completed = await detail(receipt.completedChatId);
  assert.equal(completed.agents.at(-1).run.state, 'COMPLETED');
  assert.ok(completed.agents.at(-1).run.stateSnapshot.handoffs.length >= 3);
  assert.equal(completed.agents.at(-1).run.stateSnapshot.ticketInfo.ticketId, receipt.createdTicketId);
  assert.ok(completed.retrievals.length >= 1);

  const waiting = await detail(receipt.waitingChatId);
  assert.equal(waiting.agents.at(-1).run.state, 'WAITING_APPROVAL');
  assert.equal(waiting.agents.at(-1).run.approvalId, receipt.waitingApprovalId);
  assert.ok(waiting.agents.at(-1).run.stateSnapshot.diagnosis);

  // Also test approving & resuming the persisted WAITING_APPROVAL run across the restart!
  const resumeMock = createServer(async (req, res) => {
    let raw = '';
    for await (const chunk of req) raw += chunk;
    const input = JSON.parse(raw);
    const msgs = input.messages ?? [];
    const sys = msgs[0]?.content ?? '';
    const lastUser = [...msgs].reverse().find(m => m.role === 'user')?.content ?? '';
    if (sys.includes('主管智能体') && lastUser.includes('结构化调度决策')) {
      return writeSse(res, input.model, { text: JSON.stringify({
        complexity: 'COMPLEX', intent: '汇总', nextNode: 'synthesize',
        goal: '汇总', parameters: {}, stopCondition: '完成', reason: '重启恢复并确认工单创建后汇总答复', useLastAgentAnswer: false, question: null,
      }) });
    }
    if (sys.includes('【工单管理专家】')) {
      return writeSse(res, input.model, { text: '工单已审批并执行创建。' });
    }
    const synState = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
    return writeSse(res, input.model, { text: `重启恢复完成：已关联模拟诊断与手册并确认创建工单 ${synState.ticketInfo?.ticketNumber ?? ''}。` });
  });
  await new Promise(resolve => resumeMock.listen(28581, '127.0.0.1', resolve));
  try {
    const beforeCount = (await api('/tickets')).length;
    const decided = await api(`${chat}/${receipt.waitingChatId}/tools/${receipt.waitingApprovalId}/decision`, 'POST', { approve: true });
    assert.equal(decided.state, 'EXECUTED');
    const resumed = await streamTurn(receipt.waitingChatId, {}, { pathSuffix: `/agents/${receipt.waitingRunId}/resume` });
    assert.equal(resumed.done?.at(-1)?.state, 'COMPLETE');
    assert.equal((await api('/tickets')).length, beforeCount + 1);
    const after = await detail(receipt.waitingChatId);
    assert.equal(after.agents.at(-1).run.state, 'COMPLETED');
    assert.equal(after.tools.filter(t => t.name === 'create_ticket').length, 1);
  } finally {
    resumeMock.closeAllConnections();
    await new Promise(resolve => resumeMock.close(resolve));
  }
  console.log('PASS Restart inspection & post-restart resume: Multi-Agent stateSnapshot, handoffs, citations, approval, and resume preserved across restart');
}

async function runExceptions() {
  // Run against a short-timeout isolated backend (28680) pointing to mock model (28681) and controllable mock MCP (28683)
  const mcpPort = Number(args[2] ?? 28683);
  const modelPort = Number(args[3] ?? 28681);
  let mcpMode = 'ok';
  let modelMode = 'normal';

  const mockMcp = createServer(async (req, res) => {
    let raw = '';
    for await (const chunk of req) raw += chunk;
    const rpc = JSON.parse(raw);
    if (mcpMode === 'down') {
      res.destroy();
      return;
    }
    if (rpc.method === 'initialize') {
      res.setHeader('Mcp-Session-Id', 'exc-sess');
      res.setHeader('Content-Type', 'application/json');
      return res.end(JSON.stringify({
        jsonrpc: '2.0', id: rpc.id,
        result: { protocolVersion: '2025-11-25', capabilities: { tools: {} }, serverInfo: { name: 'itpilot-mcp-server', version: '1.0' } },
      }));
    }
    if (rpc.method === 'notifications/initialized') {
      res.statusCode = 202;
      return res.end();
    }
    if (rpc.method === 'tools/list') {
      res.setHeader('Content-Type', 'application/json');
      return res.end(JSON.stringify({
        jsonrpc: '2.0', id: rpc.id,
        result: { tools: [{ name: 'check_vpn_status', description: 'Check VPN', inputSchema: { type: 'object', additionalProperties: false, properties: {}, required: [] } }] },
      }));
    }
    if (rpc.method === 'ping') {
      res.setHeader('Content-Type', 'application/json');
      return res.end(JSON.stringify({ jsonrpc: '2.0', id: rpc.id, result: {} }));
    }
    if (rpc.method === 'tools/call') {
      if (mcpMode === 'hang') {
        await sleep(2500);
        return res.end();
      }
      res.setHeader('Content-Type', 'application/json');
      return res.end(JSON.stringify({
        jsonrpc: '2.0', id: rpc.id,
        result: {
          isError: false,
          structuredContent: { dataset: 'SIMULATED_COMPANY', serviceStatus: { service: 'VPN', status: 'DEGRADED', summary: 'Mock VPN degraded', incidentId: 'INC-0101' } },
        },
      }));
    }
    res.statusCode = 404;
    res.end();
  });

  const mockModel = createServer(async (req, res) => {
    if (modelMode === 'down') {
      res.destroy();
      return;
    }
    if (modelMode === 'slow_stream') {
      await sleep(3000);
      return res.end();
    }
    let raw = '';
    for await (const chunk of req) raw += chunk;
    const input = JSON.parse(raw);
    const msgs = input.messages ?? [];
    const sys = msgs[0]?.content ?? '';
    const lastUser = [...msgs].reverse().find(m => m.role === 'user')?.content ?? '';
    const obs = msgs.filter(m => m.role === 'tool').map(m => JSON.parse(m.content));

    if (modelMode === 'slow_task') {
      await sleep(900); // each step 900ms, multiple dispatches exceed 3000ms task timeout
    }

    if (sys.includes('主管智能体') && lastUser.includes('结构化调度决策')) {
      const st = JSON.parse(lastUser.replace(/^.*?\n(\{[\s\S]*\})$/m, '$1'));
      const reqText = st.originalRequest ?? '';
      const done = (st.completedTasks ?? []).map(t => t.agentId);
      if (st.approvalStatus?.state === 'EXECUTED') {
        return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'SIMPLE', intent: '汇总', nextNode: 'synthesize', goal: '汇总', parameters: {}, stopCondition: 'ok', reason: '审批通过', useLastAgentAnswer: false, question: null }) });
      }
      if (reqText.includes('[TASK_TIMEOUT]')) {
        const next = !done.includes('diagnostic_agent') ? 'diagnostic_agent' : (!done.includes('knowledge_agent') ? 'knowledge_agent' : 'ticket_agent');
        return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'COMPLEX', intent: '超时测试', nextNode: next, goal: 'step ' + done.length, parameters: {}, stopCondition: 'ok', reason: 'step', useLastAgentAnswer: false, question: null }) });
      }
      if (reqText.includes('[WAIT_TIME]')) {
        if (!done.includes('ticket_agent')) {
          return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'SIMPLE', intent: '建单', nextNode: 'ticket_agent', goal: '创建审批单', parameters: {}, stopCondition: 'pending', reason: '建单', useLastAgentAnswer: false, question: null }) });
        }
        return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'SIMPLE', intent: '汇总', nextNode: 'synthesize', goal: '汇总', parameters: {}, stopCondition: 'ok', reason: '完成', useLastAgentAnswer: false, question: null }) });
      }
      if (!done.includes('diagnostic_agent')) {
        return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'MEDIUM', intent: '诊断', nextNode: 'diagnostic_agent', goal: '查VPN', parameters: {}, stopCondition: 'ok', reason: '诊断', useLastAgentAnswer: true, question: null }) });
      }
      return writeSse(res, input.model, { text: JSON.stringify({ complexity: 'MEDIUM', intent: '汇总', nextNode: 'synthesize', goal: '汇总', parameters: {}, stopCondition: 'ok', reason: '完成', useLastAgentAnswer: true, question: null }) });
    }
    if (sys.includes('【故障诊断专家】')) {
      if (!obs.length) return writeSse(res, input.model, { toolCalls: [makeToolCall('mcp__check_vpn_status', {})] });
      return writeSse(res, input.model, { text: '故障现象：VPN\n已执行检查：VPN\n相关证据：模拟企业数据，状态=' + JSON.stringify(obs[0]) + '\n可能原因：测试\n处理建议：测试\n未解决问题：无\n是否需要人工介入：否' });
    }
    if (sys.includes('【工单管理专家】')) {
      if (!obs.length) return writeSse(res, input.model, { toolCalls: [makeToolCall('create_ticket', { title: 'Wait-Exclusion-' + randomUUID().slice(0, 6), description: 'Test wait time exclusion', priority: 'NORMAL' })] });
      return writeSse(res, input.model, { text: '待审批。' });
    }
    return writeSse(res, input.model, { text: '完成：工单业务状态为待处理（PENDING），模拟数据。' });
  });

  await new Promise(resolve => mockMcp.listen(mcpPort, '127.0.0.1', resolve));
  await new Promise(resolve => mockModel.listen(modelPort, '127.0.0.1', resolve));
  try {
    // Wait for McpClient background monitor or refresh /mcp so catalog discovers check_vpn_status
    const ov = await api('/mcp');
    assert.equal(ov.server.state, 'CONNECTED');

    // 1. MCP call timeout
    mcpMode = 'hang';
    const cMcpTimeout = await createChat();
    await streamTurn(cMcpTimeout.id, { text: '[MCP_TIMEOUT] 检查VPN', mode: 'MULTI_AGENT' });
    const dMcpTimeout = await detail(cMcpTimeout.id);
    assert.ok(dMcpTimeout.tools.some(t => t.name === 'mcp__check_vpn_status' && t.state === 'FAILED' && t.result?.failureKind === 'MCP_CALL_TIMEOUT'));
    console.log('PASS Exception: MCP_CALL_TIMEOUT');

    // 2. MCP unavailable
    mcpMode = 'down';
    const cMcpDown = await createChat();
    await streamTurn(cMcpDown.id, { text: '[MCP_DOWN] 检查VPN', mode: 'MULTI_AGENT' });
    const dMcpDown = await detail(cMcpDown.id);
    assert.ok(dMcpDown.tools.some(t => t.name === 'mcp__check_vpn_status' && t.state === 'FAILED' && t.result?.failureKind === 'MCP_UNAVAILABLE'));
    console.log('PASS Exception: MCP_UNAVAILABLE');

    // 3. Model stream timeout
    mcpMode = 'ok';
    modelMode = 'slow_stream';
    const cModelTimeout = await createChat();
    const sModelTimeout = await streamTurn(cModelTimeout.id, { text: '模型流式超时测试', mode: 'MULTI_AGENT' });
    assert.equal(sModelTimeout.error?.at(-1)?.failureKind, 'MODEL_STREAM_TIMEOUT');
    console.log('PASS Exception: MODEL_STREAM_TIMEOUT');

    // 4. Overall task timeout
    modelMode = 'slow_task';
    const cTaskTimeout = await createChat();
    const sTaskTimeout = await streamTurn(cTaskTimeout.id, { text: '[TASK_TIMEOUT] 总预算超时测试', mode: 'MULTI_AGENT' });
    assert.equal(sTaskTimeout.error?.at(-1)?.failureKind, 'TASK_TIMEOUT');
    console.log('PASS Exception: TASK_TIMEOUT');

    // 5. Wait time excluded from active task timeout (wait > taskTimeoutMs while WAITING_APPROVAL, then resume!)
    modelMode = 'normal';
    const cWait = await createChat();
    await streamTurn(cWait.id, { text: '[WAIT_TIME] 等待审批不计入活跃超时', mode: 'MULTI_AGENT' });
    const dWait = await detail(cWait.id);
    const waitRun = dWait.agents.at(-1).run;
    const waitTool = dWait.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
    assert.equal(waitRun.state, 'WAITING_APPROVAL');
    await sleep(3600); // Longer than the 3000ms task timeout configured on the exception QA instance!
    const approved = await api(`${chat}/${cWait.id}/tools/${waitTool.id}/decision`, 'POST', { approve: true });
    assert.equal(approved.state, 'EXECUTED');
    const resumed = await streamTurn(cWait.id, {}, { pathSuffix: `/agents/${waitRun.id}/resume` });
    assert.equal(resumed.done?.at(-1)?.state, 'COMPLETE', 'Wait time must NOT count against active task timeout');
    console.log('PASS Exception: Approval wait time excluded from active task timeout');

    // 6. Model connection unavailable (close model server before request)
    await new Promise(resolve => mockModel.close(resolve));
    const cModelDown = await createChat();
    const sModelDown = await streamTurn(cModelDown.id, { text: '模型断连测试', mode: 'MULTI_AGENT' });
    assert.equal(sModelDown.error?.at(-1)?.failureKind, 'MODEL_UNAVAILABLE');
    console.log('PASS Exception: MODEL_UNAVAILABLE');
  } finally {
    if (mockMcp.listening) {
      mockMcp.closeAllConnections();
      await new Promise(resolve => mockMcp.close(resolve));
    }
    if (mockModel.listening) {
      mockModel.closeAllConnections();
      await new Promise(resolve => mockModel.close(resolve));
    }
  }
}

async function runLive() {
  const overview = await api('/chat/agents');
  assert.equal(overview.agents.length, 3);
  const kbs = await api('/knowledge');
  assert.ok(kbs.length > 0, 'Expected seeded KB on 18573');

  // Scenario 1: Knowledge Q&A
  const c1 = await createChat();
  const s1 = await streamTurn(c1.id, { text: '公司VPN动态验证码的有效期是多少？请直接回答并参考公司知识库。', mode: 'MULTI_AGENT' });
  assert.equal(s1.done?.at(-1)?.state, 'COMPLETE', s1.error?.at(-1)?.message);
  assert.match(s1.deltaText, /30\s*秒|三十秒/);
  const d1 = await detail(c1.id);
  assert.equal(d1.agents.at(-1).run.stateSnapshot.completedTasks[0].agentId, 'knowledge_agent');
  assert.ok(d1.retrievals.length > 0 && d1.retrievals[0].trace.sources.some(s => s.documentName === 'vpn.md'));
  console.log('LIVE PASS Scenario 1: conv=' + c1.id + ' tasks=' + d1.agents.at(-1).run.stateSnapshot.completedTasks.map(t => t.agentId).join(','));

  // Scenario 2: Ticket IT-00007 Query (PENDING -> 待处理)
  const c2 = await createChat();
  const s2 = await streamTurn(c2.id, { text: '请帮我查询工单 IT-00007 的当前详细信息和业务状态。', mode: 'MULTI_AGENT' });
  assert.equal(s2.done?.at(-1)?.state, 'COMPLETE', s2.error?.at(-1)?.message);
  assert.match(s2.deltaText, /待处理|PENDING/);
  const d2 = await detail(c2.id);
  assert.equal(d2.agents.at(-1).run.stateSnapshot.completedTasks[0].agentId, 'ticket_agent');
  console.log('LIVE PASS Scenario 2: conv=' + c2.id + ' ticketStatus=' + d2.agents.at(-1).run.stateSnapshot.ticketInfo?.statusLabel);

  // Scenario 3: Device fault diagnosis (DEV-0001)
  const c3 = await createChat();
  const s3 = await streamTurn(c3.id, { text: '设备 DEV-0001 连不上公司VPN，请帮我排查设备、办公网和VPN状态。', mode: 'MULTI_AGENT' });
  assert.equal(s3.done?.at(-1)?.state, 'COMPLETE', s3.error?.at(-1)?.message);
  assert.match(s3.deltaText, /模拟|SIMULATED/);
  const d3 = await detail(c3.id);
  assert.ok(d3.agents.at(-1).run.stateSnapshot.completedTasks.some(t => t.agentId === 'diagnostic_agent'));
  assert.ok(d3.tools.some(t => t.name.startsWith('mcp__') && t.state === 'EXECUTED'));
  console.log('LIVE PASS Scenario 3: conv=' + c3.id + ' mcpTools=' + d3.tools.map(t => t.name).join(','));

  // Scenario 4a (Live): Approval rejection creates 0 tickets
  const rejectTag = 'MA拒绝-' + randomUUID().slice(0, 6);
  const beforeCount = (await api('/tickets')).length;
  const c4Reject = await createChat();
  const s4Rej = await streamTurn(c4Reject.id, {
    text: `请帮我创建一个普通优先级工单，标题包含「${rejectTag}」，描述为测试人工审批拒绝流程，不需要做设备诊断。`,
    mode: 'MULTI_AGENT',
  });
  assert.equal(s4Rej.done?.at(-1)?.state, 'COMPLETE', s4Rej.error?.at(-1)?.message);
  const d4Reject = await detail(c4Reject.id);
  const pendingRej = d4Reject.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
  assert.ok(pendingRej, 'Expected PENDING create_ticket approval for rejection check');
  assert.equal((await api('/tickets')).length, beforeCount, 'No ticket may be created before approval decision');
  const rejectedRes = await api(`${chat}/${c4Reject.id}/tools/${pendingRej.id}/decision`, 'POST', { approve: false });
  assert.equal(rejectedRes.state, 'CANCELLED');
  assert.equal((await detail(c4Reject.id)).agents.at(-1).run.state, 'CANCELLED');
  assert.equal((await api('/tickets')).length, beforeCount, 'Rejecting approval must create 0 tickets');
  console.log('LIVE PASS Scenario 4a (Reject): conv=' + c4Reject.id + ' state=CANCELLED tickets=' + beforeCount);

  // Scenario 4b (Live): Full cross-agent collaboration -> approve -> 1 ticket -> resume
  const titleTag = 'MA验收-' + randomUUID().slice(0, 6);
  const c4 = await createChat();
  const s4 = await streamTurn(c4.id, {
    text: `我的电脑DEV-0001 VPN连接不上，帮我检查设备、网络和VPN服务状态，再查一下公司的处理手册。如果不能解决，就帮我创建高优先级工单，工单标题包含「${titleTag}」。`,
    mode: 'MULTI_AGENT',
  });
  assert.equal(s4.done?.at(-1)?.state, 'COMPLETE', s4.error?.at(-1)?.message);
  const d4Wait = await detail(c4.id);
  const run4 = d4Wait.agents.at(-1).run;
  const pending = d4Wait.tools.find(t => t.name === 'create_ticket' && t.state === 'PENDING');
  assert.equal(run4.state, 'WAITING_APPROVAL', 'Expected WAITING_APPROVAL, got ' + run4.state);
  assert.ok(pending, 'Expected PENDING create_ticket approval');
  assert.equal((await api('/tickets')).length, beforeCount, 'No ticket may be created before approval');
  const approved = await api(`${chat}/${c4.id}/tools/${pending.id}/decision`, 'POST', { approve: true });
  assert.equal(approved.state, 'EXECUTED');
  assert.equal((await api('/tickets')).length, beforeCount + 1);
  const res4 = await streamTurn(c4.id, {}, { pathSuffix: `/agents/${run4.id}/resume` });
  assert.equal(res4.done?.at(-1)?.state, 'COMPLETE', res4.error?.at(-1)?.message);
  const ticketNo = 'IT-' + String(approved.result.id).padStart(5, '0');
  assert.ok(res4.deltaText.includes(ticketNo), 'Final answer missing ' + ticketNo);
  const d4Done = await detail(c4.id);
  assert.equal(d4Done.agents.at(-1).run.state, 'COMPLETED');
  console.log('LIVE PASS Scenario 4: conv=' + c4.id + ' created=' + ticketNo + ' agents=' + d4Done.agents.at(-1).run.stateSnapshot.completedTasks.map(t => t.agentId).join('->'));

  // Scenario 6 regression: SINGLE_AGENT & KNOWLEDGE_RAG
  const cSingle = await createChat();
  const sSingle = await streamTurn(cSingle.id, { text: '请查询工单 IT-00007 的业务状态。', mode: 'SINGLE_AGENT' });
  assert.equal(sSingle.done?.at(-1)?.state, 'COMPLETE', sSingle.error?.at(-1)?.message);
  const cRag = await createChat();
  const sRag = await streamTurn(cRag.id, { text: '公司VPN验证码有效期是多久？', knowledgeId: kbs[0].id, mode: 'KNOWLEDGE_RAG' });
  assert.equal(sRag.done?.at(-1)?.state, 'COMPLETE', sRag.error?.at(-1)?.message);
  assert.match(sRag.deltaText, /30\s*秒|三十秒/);
  console.log('LIVE PASS Scenario 6 Regression: SINGLE_AGENT conv=' + cSingle.id + ', KNOWLEDGE_RAG conv=' + cRag.id);
}

if (mode === '--fixture') await runFixture();
else if (mode === '--inspect') await runInspect();
else if (mode === '--exceptions') await runExceptions();
else if (mode === '--live') await runLive();
else throw new Error('Usage: node scripts/verify-multiagent.mjs [--fixture|--inspect|--exceptions|--live] [baseUrl] [receiptPath]');
