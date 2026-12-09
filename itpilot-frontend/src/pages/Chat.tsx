import { PlusOutlined, RobotOutlined, SendOutlined, StopOutlined } from '@ant-design/icons';
import { Alert, Button, Input, Popconfirm, Select, Space, Tag } from 'antd';
import { useEffect, useRef, useState } from 'react';
import ReactMarkdown from 'react-markdown';
import remarkGfm from 'remark-gfm';
import { Link } from 'react-router-dom';
import {
  createConversation, decideTool, deleteConversation, getConversation, listConversations,
  resumeAgent, stopGeneration, streamMessage, type AgentTrace, type ChatMessage, type Conversation,
  type ConversationDetail, type ExecutionMode, type ToolCall,
} from '../services/ai';
import { ticketNumber } from '../components/TicketDisplay';
import RetrievalSources from '../components/RetrievalSources';
import { listKnowledge, type KnowledgeBase } from '../services/knowledge';
import ContextUsage from '../components/ContextUsage';
import MultiAgentPanel, { modeLabels, toolDisplayNames } from '../components/MultiAgentPanel';

const toolStates = {
  PENDING: ['待确认', 'gold'], EXECUTED: ['已执行', 'green'], CANCELLED: ['已取消', 'default'], FAILED: ['失败', 'red'],
} as const;
const priorities: Record<string, string> = { LOW: '低', NORMAL: '普通', HIGH: '高' };
const statuses: Record<string, string> = { PENDING: '待处理', IN_PROGRESS: '处理中', RESOLVED: '已解决', CLOSED: '已关闭' };
const failureText = (error: unknown) => error instanceof Error ? error.message : '请求失败，请重试';

function stripThinking(text: string): string {
  return text.replace(/<think>[\s\S]*?<\/think>/gi, '').replace(/<think>[\s\S]*$/gi, '').trimStart();
}

function toolSummary(call: ToolCall) {
  const args = call.arguments;
  if (call.name === 'create_ticket' && typeof args.title === 'string') {
    return <><strong>{args.title}</strong><p>{String(args.description ?? '')}</p>
      <span className="muted">优先级 {priorities[String(args.priority)] ?? '未指定'}</span></>;
  }
  if (typeof args.ticketId === 'number') {
    return <span>{ticketNumber(args.ticketId)}{typeof args.status === 'string' && ' · ' + (statuses[args.status] ?? args.status)}</span>;
  }
  if (typeof args.limit === 'number') return <span>最近{args.limit}条工单</span>;
  return null;
}

function ToolCard({ call, deciding, locked, decide }: {
  call: ToolCall; deciding: boolean; locked: boolean; decide: (approve: boolean) => void;
}) {
  const [label, color] = toolStates[call.state];
  const result = call.result as { id?: unknown; message?: string } | null;
  return <article className="chat-tool">
    <div className="chat-tool-title"><strong>{toolDisplayNames[call.name] ?? call.name}</strong><Space size={2}>
      <Tag color={call.name.startsWith('mcp__') ? 'blue' : 'default'}>{call.name.startsWith('mcp__') ? 'MCP' : '本地'}</Tag>
      <Tag color={color}>{label}</Tag>
    </Space></div>
    {toolSummary(call)}
    {call.state === 'PENDING' && <Space wrap className="chat-tool-actions">
      <Button type="primary" size="small" loading={deciding} disabled={locked && !deciding}
        onClick={() => decide(true)}>确认{call.name === 'create_ticket' ? '创建' : '修改'}</Button>
      <Button size="small" disabled={locked} onClick={() => decide(false)}>取消操作</Button>
    </Space>}
    {typeof result?.id === 'number' && <Link to={'/tickets/' + result.id}>{ticketNumber(result.id)}</Link>}
    {result?.message && <p>{result.message}</p>}
    {call.state === 'EXECUTED' && call.result != null &&
      <details><summary>查看工具结果</summary><pre>{JSON.stringify(call.result, null, 2)}</pre></details>}
  </article>;
}

interface ActiveRequest { conversationId?: number; requestId: string; controller: AbortController }
type SelectableMode = 'AUTO' | 'MULTI_AGENT' | 'SINGLE_AGENT' | 'KNOWLEDGE_RAG';

export default function Chat() {
  const [conversations, setConversations] = useState<Conversation[]>([]);
  const [detail, setDetail] = useState<ConversationDetail | null>(null);
  const [input, setInput] = useState('');
  const [busy, setBusy] = useState(false);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [deciding, setDeciding] = useState<string | null>(null);
  const [libraries, setLibraries] = useState<KnowledgeBase[]>([]);
  const [mode, setMode] = useState<SelectableMode>('AUTO');
  const [knowledgeId, setKnowledgeId] = useState<number>();
  const active = useRef<ActiveRequest | null>(null);
  const bottom = useRef<HTMLDivElement | null>(null);

  useEffect(() => {
    let mounted = true;
    void listKnowledge().then(rows => { if (mounted) setLibraries(rows); })
      .catch(error => { if (mounted) setError(failureText(error)); });
    void listConversations().then(async rows => {
      if (!mounted) return;
      setConversations(rows);
      if (rows.length) {
        const first = await getConversation(rows[0].id);
        if (mounted) setDetail(first);
      }
    }).catch(error => { if (mounted) setError(failureText(error)); })
      .finally(() => { if (mounted) setLoading(false); });
    return () => {
      mounted = false;
      const run = active.current;
      if (run?.conversationId) void stopGeneration(run.conversationId, run.requestId).catch(() => {});
      run?.controller.abort();
    };
  }, []);

  useEffect(() => { if (busy) bottom.current?.scrollIntoView({ block: 'nearest' }); }, [detail, busy]);

  async function read(id: number) {
    setLoading(true);
    setError('');
    try { setDetail(await getConversation(id)); }
    catch (error) { setError(failureText(error)); }
    finally { setLoading(false); }
  }

  async function newConversation() {
    setLoading(true);
    setError('');
    setInput('');
    try {
      const conversation = await createConversation();
      setConversations(previous => [conversation, ...previous]);
      setDetail({ conversation, messages: [], tools: [] });
    } catch (error) { setError(failureText(error)); }
    finally { setLoading(false); }
  }

  async function remove(id: number) {
    setLoading(true);
    setError('');
    try {
      await deleteConversation(id);
      const rows = await listConversations();
      setConversations(rows);
      if (detail?.conversation.id === id) setDetail(rows.length ? await getConversation(rows[0].id) : null);
    } catch (error) { setError(failureText(error)); }
    finally { setLoading(false); }
  }

  async function send(value: string, approvedAgentId?: string) {
    const text = value.trim();
    if ((!text && !approvedAgentId) || active.current || loading) return;
    const run: ActiveRequest = { requestId: crypto.randomUUID(), controller: new AbortController() };
    active.current = run;
    setBusy(true);
    setError('');
    setInput('');
    let messageId = -2;
    let started = false;
    try {
      const conversation = detail?.conversation ?? await createConversation();
      run.conversationId = conversation.id;
      run.controller.signal.throwIfAborted();
      setDetail(previous => ({
        conversation,
        tools: previous?.tools ?? [],
        retrievals: previous?.retrievals ?? [],
        agents: previous?.agents ?? [],
        contextTraces: previous?.contextTraces ?? [],
        messages: [...(previous?.messages ?? []),
          ...(!approvedAgentId ? [{ id: -1, role: 'USER' as const, content: text, state: 'COMPLETE' as const, usage: null }] : []),
          { id: messageId, role: 'ASSISTANT', content: '', state: 'GENERATING', usage: null }],
      }));
      const handleEvent: Parameters<typeof streamMessage>[4] = event => {
        if (event.type === 'error') {
          setError(event.failureLabel ? `[${event.failureLabel}] ${event.message}` : event.message);
          return;
        }
        if (event.type === 'start') {
          started = true;
          const oldId = messageId;
          messageId = event.messageId;
          setDetail(current => current && ({
            ...current, messages: current.messages.map(message => message.id === oldId ? { ...message, id: event.messageId } : message),
          }));
        }
        if (event.type === 'delta') {
          const id = messageId;
          setDetail(current => current && ({
            ...current, messages: current.messages.map(message => message.id === id
              ? { ...message, content: message.content + event.text } : message),
          }));
        }
        if (event.type === 'tool') {
          const item = event.call;
          setDetail(current => current && ({
            ...current, tools: [...current.tools.filter(tool => tool.id !== item.id), item],
          }));
        }
        if (event.type === 'agent') {
          const trace = event.trace;
          setDetail(current => current && ({
            ...current, agents: [...(current.agents ?? []).filter(item => item.run.id !== trace.run.id), trace],
          }));
        }
        if (event.type === 'context') {
          const trace = event.trace;
          setDetail(current => current && ({
            ...current, contextTraces: [...(current.contextTraces ?? []).filter(item => item.messageId !== trace.messageId), trace],
          }));
        }
        if (event.type === 'sources') {
          const id = messageId;
          setDetail(current => current && ({
            ...current,
            retrievals: [...(current.retrievals ?? []).filter(item => item.messageId !== id), { messageId: id, trace: event.trace }],
          }));
        }
        if (event.type === 'done') {
          setDetail(current => current && ({
            ...current, messages: current.messages.map(message => message.id === event.messageId
              ? { ...message, state: event.state, usage: event.usage } : message),
          }));
        }
      };
      if (approvedAgentId) {
        await resumeAgent(conversation.id, approvedAgentId, run.requestId, run.controller.signal, handleEvent);
      } else {
        const waitingMode = detail?.agents?.find(t => t.run.state === 'WAITING_USER_INPUT')?.run.executionMode;
        const selectedMode: ExecutionMode = waitingInput && waitingMode ? waitingMode : mode;
        const selectedKb = !waitingInput && selectedMode === 'KNOWLEDGE_RAG'
          ? (knowledgeId ?? libraries[0]?.id)
          : undefined;
        await streamMessage(conversation.id, run.requestId, text, run.controller.signal, handleEvent,
          selectedKb, selectedMode);
      }
    } catch (error) {
      if (!run.controller.signal.aborted) setError(failureText(error));
      if (!started) setInput(text);
    } finally {
      try {
        if (run.conversationId) {
          let refreshed = await getConversation(run.conversationId);
          // The Stop request can return just before persistence finishes.
          for (let tries = 0; run.controller.signal.aborted && tries < 6
            && refreshed.messages.some(message => message.state === 'GENERATING'); tries++) {
            await new Promise(resolve => setTimeout(resolve, 250));
            refreshed = await getConversation(run.conversationId);
          }
          setDetail(refreshed);
          setConversations(await listConversations());
        }
      } catch (error) {
        setError(failureText(error));
      } finally {
        active.current = null;
        setBusy(false);
      }
    }
  }

  function stop() {
    const run = active.current;
    if (!run) return;
    if (run.conversationId) void stopGeneration(run.conversationId, run.requestId).catch(error => setError(failureText(error)));
    run.controller.abort();
  }

  async function decide(call: ToolCall, approve: boolean) {
    if (!detail || deciding) return;
    const id = detail.conversation.id;
    setDeciding(call.id);
    setError('');
    try {
      const updated = await decideTool(id, call.id, approve);
      const refreshed = await getConversation(id);
      setDetail(current => current?.conversation.id === id ? refreshed : current);
      const agent = refreshed.agents?.find(trace => trace.run.approvalId === call.id
        && trace.run.state === 'WAITING_APPROVAL');
      if (approve && updated.state === 'EXECUTED' && agent) await send('', agent.run.id);
    } catch (error) { setError(failureText(error)); }
    finally { setDeciding(null); }
  }

  async function cancelWaiting(trace: AgentTrace) {
    if (!detail) return;
    const id = detail.conversation.id;
    setLoading(true);
    setError('');
    try {
      await stopGeneration(id, trace.run.requestId);
      setDetail(await getConversation(id));
    } catch (error) { setError(failureText(error)); }
    finally { setLoading(false); }
  }

  const locked = loading || busy || deciding !== null;
  const waitingInput = detail?.agents?.some(trace => trace.run.state === 'WAITING_USER_INPUT');
  const waitingModeRaw = detail?.agents?.find(trace => trace.run.state === 'WAITING_USER_INPUT')?.run.executionMode;
  const lockedSelectMode: SelectableMode = waitingModeRaw === 'SINGLE_AGENT' ? 'SINGLE_AGENT'
    : waitingModeRaw === 'KNOWLEDGE_RAG' ? 'KNOWLEDGE_RAG' : 'MULTI_AGENT';
  const awaitingApproval = detail?.agents?.some(trace => trace.run.state === 'WAITING_APPROVAL');
  const messages = detail?.messages ?? [];

  function showMessage(message: ChatMessage) {
    const assistant = message.role === 'ASSISTANT';
    const sources = detail?.retrievals?.find(item => item.messageId === message.id)?.trace;
    const agent = detail?.agents?.find(item => item.run.messageId === message.id);
    const context = detail?.contextTraces?.find(item => item.messageId === message.id);
    const messageTools = detail?.tools.filter(call => call.messageId === message.id) ?? [];
    const cleanedText = assistant ? stripThinking(message.content) : message.content;
    const displayContent = sources ? cleanedText.replace(/\[S\d+\]/gi, '') : cleanedText;

    return <div id={'message-' + message.id} key={message.id} className={'chat-message ' + (assistant ? 'assistant' : 'user')}>
      <div className={'bubble ' + (assistant ? 'assistant markdown' : 'user')}>
        {assistant && displayContent ? <ReactMarkdown remarkPlugins={[remarkGfm]} skipHtml
          disallowedElements={sources ? ['img', 'a'] : ['img']} unwrapDisallowed>
          {displayContent}
        </ReactMarkdown> : cleanedText}
        {assistant && message.state === 'GENERATING' && !cleanedText && <span className="muted">正在生成…</span>}
        {assistant && message.state === 'STOPPED' && <span className="muted chat-message-state">已停止生成</span>}
        {assistant && message.state === 'FAILED' && <span className="muted chat-message-state">生成失败</span>}
        {assistant && agent && (
          <div className="chat-message-meta">
            <Tag color="geekblue">{modeLabels[agent.run.executionMode ?? ''] ?? agent.run.executionMode}</Tag>
            {agent.run.usedModelName && (
              <Tag color="blue">{agent.run.usedModelName}{agent.run.usedProvider ? ` · ${agent.run.usedProvider}` : ''}</Tag>
            )}
            {agent.run.firstTokenMs != null && <span className="muted">首Token {agent.run.firstTokenMs}ms</span>}
            {(agent.run.fallbackCount ?? 0) > 0 && <Tag color="orange">备用降级</Tag>}
          </div>
        )}
        {assistant && message.usage?.totalTokens != null &&
          <span className="muted chat-message-state">实际Token {message.usage.totalTokens}（输入 {message.usage.promptTokens ?? '—'}，输出 {message.usage.completionTokens ?? '—'}）</span>}
      </div>
      {messageTools.map(call =>
        <ToolCard key={call.id} call={call} locked={locked} deciding={deciding === call.id} decide={approve => {
          if (!locked) void decide(call, approve);
        }} />)}
      {agent && <MultiAgentPanel trace={agent} tools={messageTools} usage={message.usage} contextTrace={context}
        locked={locked} resume={() => void send('', agent.run.id)} cancel={() => void cancelWaiting(agent)} />}
      {sources && <RetrievalSources trace={sources} />}
      {context && <ContextUsage trace={context} />}
    </div>;
  }

  return <>
    <div className="page-title"><div><h1>AI智能服务台</h1><p>智能路由、Multi-Agent协同诊断、多模型治理与人工审批工单</p></div><Link to="/settings/model">模型治理</Link></div>
    <div className="chat-workspace">
      <aside className="panel chat-sessions" aria-label="会话">
        <div className="panel-heading"><h2>会话</h2>
          <Button size="small" aria-label="新建会话" icon={<PlusOutlined />} disabled={locked} onClick={() => void newConversation()}>新建</Button>
        </div>
        {conversations.length === 0 && !loading && <p className="muted chat-session-empty">暂无会话</p>}
        {conversations.map(item => <div className="chat-session" key={item.id}>
          <button type="button" disabled={locked} aria-current={detail?.conversation.id === item.id ? 'true' : undefined}
            onClick={() => void read(item.id)}>{item.title}</button>
          <Popconfirm title="删除这段会话及其消息？" okText="删除" cancelText="取消" onConfirm={() => remove(item.id)} disabled={locked}>
            <Button size="small" type="text" disabled={locked} aria-label={'删除会话 ' + item.title}>删除</Button>
          </Popconfirm>
        </div>)}
      </aside>
      <section className="panel chat-panel">
        {error && <Alert className="chat-error" type="error" showIcon title={error} />}
        <div className="chat-knowledge-select">
          <Space wrap>
            <Select aria-label="工作模式"
              value={waitingInput ? lockedSelectMode : mode}
              disabled={locked || waitingInput || awaitingApproval}
              onChange={(value: SelectableMode) => {
                setMode(value);
                if (value === 'KNOWLEDGE_RAG' && !knowledgeId && libraries.length > 0) {
                  setKnowledgeId(libraries[0].id);
                }
              }}
              options={[
                { label: '自动模式（智能路由）', value: 'AUTO' },
                { label: '多智能体模式（Supervisor调度）', value: 'MULTI_AGENT' },
                { label: '单智能体模式（AgentExecutor基线）', value: 'SINGLE_AGENT' },
                { label: '知识库问答模式（纯RAG检索）', value: 'KNOWLEDGE_RAG', disabled: libraries.length === 0 },
              ]} />
            {mode === 'KNOWLEDGE_RAG' && libraries.length > 0 && <Select aria-label="选择知识库"
              value={knowledgeId ?? libraries[0].id}
              disabled={locked || waitingInput || awaitingApproval}
              onChange={(value: number) => setKnowledgeId(value)}
              options={libraries.map(item => ({ label: item.name, value: item.id }))} />}
          </Space>
        </div>
        <div className="chat-log" aria-live="polite">
          {messages.length === 0 && <div className="chat-welcome"><span className="metric-icon blue"><RobotOutlined /></span>
            <h2>今天遇到了什么IT问题？</h2><div className="suggestions">
              <Button disabled={locked} onClick={() => void send('公司VPN动态验证码的有效期是多少秒？')}>VPN验证码有效期</Button>
              <Button disabled={locked} onClick={() => void send('请帮我查询工单 IT-00007 的当前状态。')}>查询工单IT-00007</Button>
              <Button disabled={locked} onClick={() => void send('我的电脑DEV-0001 VPN连接不上，帮我检查设备、网络和VPN服务状态，再查一下公司的处理手册。如果不能解决，就帮我创建高优先级工单。')}>跨智能体排障与建单</Button>
            </div></div>}
          {messages.map(showMessage)}
          <div ref={bottom} />
        </div>
        <form className="composer" onSubmit={event => { event.preventDefault(); void send(input); }}>
          <Input aria-label="描述问题" placeholder={waitingInput ? '补充Agent需要的信息' : '描述你遇到的问题（自动模式将智能选择最优执行路径）'}
            maxLength={4000} value={input} disabled={locked || awaitingApproval}
            onChange={event => setInput(event.target.value)} />
          {busy ? <Button danger icon={<StopOutlined />} onClick={stop}>停止生成</Button>
            : <Button type="primary" aria-label="发送消息" htmlType="submit" icon={<SendOutlined />}
              disabled={!input.trim() || locked || awaitingApproval}>发送</Button>}
        </form>
      </section>
    </div>
  </>;
}
