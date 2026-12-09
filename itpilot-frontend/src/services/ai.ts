import type { RetrievalTrace } from './knowledge';

export interface Conversation { id: number; title: string; createdAt: string; updatedAt: string }
export interface Usage { promptTokens: number | null; completionTokens: number | null; totalTokens: number | null }
export interface ChatMessage {
  id: number; role: 'USER' | 'ASSISTANT'; content: string;
  state: 'GENERATING' | 'COMPLETE' | 'STOPPED' | 'FAILED'; usage: Usage | null;
}
export interface ToolCall {
  id: string; messageId: number; name: string; arguments: Record<string, unknown>;
  state: 'PENDING' | 'EXECUTED' | 'CANCELLED' | 'FAILED'; result: unknown;
}
export type ExecutionMode = 'AUTO' | 'DIRECT_CHAT' | 'MULTI_AGENT' | 'SINGLE_AGENT' | 'KNOWLEDGE_RAG' | 'FIXED_WORKFLOW';
export interface MultiAgentStateView {
  executionMode?: ExecutionMode;
  originalRequest?: string;
  currentGoal?: string;
  currentAgent?: string | null;
  completedTasks?: {
    step: number; agentId: string; agentName: string; goal: string;
    status: string; summary: string; elapsedMs: number; toolsUsed: string[];
  }[];
  pendingTasks?: string[];
  requiredAgents?: string[];
  deviceInfo?: Record<string, unknown>;
  ragEvidence?: {
    queries: string[]; ranking: string; warnings: string[];
    citations: {
      reference: string; chunkId: number; documentId: number; documentName: string;
      ordinal: number; page: number | null; heading: string | null; excerpt: string;
      rankScore: number; rerankScore: number | null;
    }[];
  };
  mcpResults?: {
    tool: string; arguments: Record<string, unknown>; state: string;
    dataset: string | null; data: Record<string, unknown>; error: string | null;
    failureKind: string | null; elapsedMs: number;
  }[];
  diagnosis?: {
    symptom: string; checksPerformed: string[]; evidence: string[];
    probableCauses: string[]; recommendations: string[]; unresolvedIssues: string[];
    needsHumanIntervention: boolean; simulatedDataNotice: string; summary: string;
  } | null;
  ticketInfo?: {
    ticketId: number | null; ticketNumber: string | null; title: string | null;
    description: string | null; priority: string | null; status: string | null;
    statusLabel: string | null; linkedDiagnosisSummary: string | null; action: string | null;
  } | null;
  approvalStatus?: {
    approvalId: string; toolName: string; state: string; label: string;
    ticketId: number | null; ticketNumber: string | null;
  } | null;
  handoffs?: {
    step: number; fromAgent: string; toAgent: string; goal: string; reason: string;
    parameters: Record<string, unknown>; resultSummary: string; elapsedMs: number;
  }[];
  lastDecision?: {
    complexity: string; intent: string; nextNode: string; goal: string;
    parameters: Record<string, unknown>; stopCondition: string; reason: string;
    useLastAgentAnswer: boolean; question: string | null;
  } | null;
  dispatchCount?: number;
  failureKind?: string | null;
  failureMessage?: string | null;
}
export type AgentState = 'RUNNING' | 'WAITING_USER_INPUT' | 'WAITING_APPROVAL' | 'COMPLETED' | 'FAILED' | 'CANCELLED';
export interface AgentTrace {
  run: {
    id: string; messageId: number; requestId: string; state: AgentState;
    approvalId: string | null; approvalState: ToolCall['state'] | null;
    rounds: number; calls: number; elapsedMs: number;
    executionMode?: ExecutionMode; currentAgent?: string | null;
    dispatches?: number; failureKind?: string | null;
    stateSnapshot?: MultiAgentStateView | null;
    traceId?: string | null;
    requestedMode?: ExecutionMode | null;
    routeReason?: string | null;
    routeElapsedMs?: number | null;
    usedModelId?: string | null;
    usedModelName?: string | null;
    usedProvider?: string | null;
    firstTokenMs?: number | null;
    retryCount?: number;
    circuitBreaks?: number;
    fallbackCount?: number;
  };
  steps: {
    id: number; kind: 'STATE' | 'TOOL' | 'SUPERVISOR' | 'AGENT' | 'HANDOFF' | 'ROUTER' | 'MODEL';
    state: string; round: number | null; name: string | null;
    summary: string | null; elapsedMs: number | null;
    agentName?: string | null; targetAgent?: string | null;
    detail?: Record<string, unknown> | null;
  }[];
}
export interface ContextTrace {
  messageId: number;
  mode: 'AGENT' | 'RAG' | 'MULTI_AGENT' | 'FIXED_WORKFLOW' | 'DIRECT_CHAT';
  modelWindow: number;
  inputBudget: number;
  outputReserve: number;
  recall: string;
  sources: { kind: string; firstMessageId: number | null; lastMessageId: number | null;
    toolCallId: string | null; messageCount: number | null; tokens: number | null; score: number | null }[];
  strategies: { name: string; historyTokens: number; rawMessages: number; coveredMessages: number }[];
  inputs: { estimatedInput: number; toolSchemaTokens: number; omittedMessages: number; providerPromptTokens: number | null }[];
  rawToolTokens: number;
  keptToolTokens: number;
}
export interface ConversationDetail {
  conversation: Conversation; messages: ChatMessage[]; tools: ToolCall[];
  retrievals?: { messageId: number; trace: RetrievalTrace }[];
  agents?: AgentTrace[];
  contextTraces?: ContextTrace[];
}
export interface ModelInput {
  baseUrl: string; model: string; apiKey?: string; temperature: number; maxTokens: number; streamUsage: boolean;
}
export interface ModelView extends Omit<ModelInput, 'apiKey'> {
  keyConfigured: boolean; keyStorageEnabled: boolean; configured: boolean;
}
export interface ChatModelInput {
  id?: string;
  name: string;
  provider: string;
  baseUrl: string;
  modelName: string;
  apiKey?: string;
  temperature: number;
  maxTokens: number;
  contextWindow: number;
  streamUsage: boolean;
  supportsFunctionCalling: boolean;
  supportsSse: boolean;
  supportsStructuredOutput: boolean;
  priority: number;
  enabled: boolean;
  isDefault?: boolean;
}
export interface ChatModelView extends Omit<ChatModelInput, 'apiKey'> {
  id: string;
  isDefault: boolean;
  keyConfigured: boolean;
  keyStorageEnabled: boolean;
  configured: boolean;
  createdAt?: string | null;
  updatedAt?: string | null;
}
export interface RoutingRuleView {
  role: string;
  roleLabel: string;
  requiresTools: boolean;
  requiresSse: boolean;
  requiresStructuredOutput: boolean;
  primaryModelId: string | null;
  fallbackModelId: string | null;
}
export interface RoutingRuleInput {
  role: string;
  primaryModelId: string | null;
  fallbackModelId: string | null;
}
export interface ModelHealthMetrics {
  modelId: string;
  name: string;
  provider: string;
  modelName: string;
  enabled: boolean;
  isDefault: boolean;
  priority: number;
  circuitState: 'CLOSED' | 'OPEN' | 'HALF_OPEN' | string;
  healthStatus: 'HEALTHY' | 'DEGRADED' | 'UNHEALTHY' | 'UNCONFIGURED' | string;
  callCount: number;
  successCount: number;
  failureCount: number;
  avgLatencyMs: number;
  avgFirstTokenMs: number | null;
  actualPromptTokens: number | null;
  actualCompletionTokens: number | null;
  actualTotalTokens: number | null;
  estimatedInputTokens: number;
  retryCount: number;
  circuitBreaks: number;
  fallbackCount: number;
  lastError: string | null;
  lastFailureAt: string | null;
}
export interface CallLogView {
  id: number;
  traceId: string;
  conversationId: number | null;
  messageId: number | null;
  executionMode: string | null;
  agentName: string | null;
  taskRole: string;
  modelId: string;
  modelName: string;
  provider: string;
  status: 'SUCCESS' | 'FAILED' | 'CIRCUIT_OPEN' | 'CANCELLED' | string;
  failureKind: string | null;
  errorMessage: string | null;
  httpStatus: number | null;
  latencyMs: number;
  firstTokenMs: number | null;
  actualPromptTokens: number | null;
  actualCompletionTokens: number | null;
  actualTotalTokens: number | null;
  estimatedInputTokens: number | null;
  retryAttempt: number;
  isFallback: boolean;
  fallbackFromModelId: string | null;
  circuitState: string;
  createdAt: string;
}
export interface ObservabilityReport {
  summary: {
    totalCalls: number;
    successCalls: number;
    failedCalls: number;
    retryCount: number;
    circuitBreaks: number;
    fallbackCount: number;
    avgLatencyMs: number;
    avgFirstTokenMs: number | null;
    actualTotalTokens: number | null;
    estimatedInputTokens: number;
  };
  models: ModelHealthMetrics[];
  recentFailures: CallLogView[];
  recentCalls: CallLogView[];
}
export interface ModelTestResult {
  connected: boolean;
  modelId: string;
  modelName: string;
  provider: string;
  latencyMs: number;
  message: string;
}

type StreamEvent =
  | { type: 'start'; messageId: number; requestId: string; traceId?: string; requestedMode?: ExecutionMode; executionMode?: ExecutionMode; routeReason?: string }
  | { type: 'delta'; text: string }
  | { type: 'tool'; call: ToolCall }
  | { type: 'agent'; trace: AgentTrace }
  | { type: 'context'; trace: ContextTrace }
  | { type: 'sources'; trace: RetrievalTrace }
  | { type: 'error'; message: string; failureKind?: string; failureLabel?: string }
  | { type: 'done'; messageId: number; state: ChatMessage['state']; usage: Usage; traceId?: string; executionMode?: ExecutionMode; usedModelName?: string; usedProvider?: string; firstTokenMs?: number; retryCount?: number; circuitBreaks?: number; fallbackCount?: number };

const chat = '/api/chat/conversations';
const model = '/api/ai/model';
const modelsApi = '/api/ai/models';

async function responseError(response: Response) {
  const body = await response.json().catch(() => null);
  return new Error(body?.message || '请求失败（HTTP ' + response.status + '）');
}

export async function request<T>(path: string, method = 'GET', payload?: object, timeout = 45000): Promise<T> {
  const form = payload instanceof FormData;
  const response = await fetch(path, {
    method, signal: AbortSignal.timeout(timeout),
    headers: payload && !form ? { 'Content-Type': 'application/json' } : undefined,
    body: form ? payload : payload ? JSON.stringify(payload) : undefined,
  });
  if (!response.ok) throw await responseError(response);
  if (response.status === 204 || response.status === 202) return undefined as T;
  return (await response.json()).data as T;
}

export const listConversations = () => request<Conversation[]>(chat);
export const createConversation = () => request<Conversation>(chat, 'POST');
export const getConversation = (id: number) => request<ConversationDetail>(chat + '/' + id);
export const deleteConversation = (id: number) => request<void>(chat + '/' + id, 'DELETE');
export const stopGeneration = (id: number, requestId: string) =>
  request<void>(chat + '/' + id + '/turns/' + requestId + '/stop', 'POST');
export const decideTool = (id: number, toolId: string, approve: boolean) =>
  request<ToolCall>(chat + '/' + id + '/tools/' + toolId + '/decision', 'POST', { approve });
export const getModel = () => request<ModelView>(model);
export const saveModel = (input: ModelInput) => request<ModelView>(model, 'PUT', input);
export const testModel = () => request<{ connected: boolean }>(model + '/test', 'POST');

export const listChatModels = () => request<ChatModelView[]>(modelsApi);
export const createChatModel = (input: ChatModelInput) => request<ChatModelView>(modelsApi, 'POST', input);
export const updateChatModel = (id: string, input: ChatModelInput) => request<ChatModelView>(modelsApi + '/' + id, 'PUT', input);
export const deleteChatModel = (id: string) => request<void>(modelsApi + '/' + id, 'DELETE');
export const testChatModel = (id: string) => request<ModelTestResult>(modelsApi + '/' + encodeURIComponent(id) + '/test', 'POST', undefined, 60000);
export const resetModelCircuit = (id: string) => request<{ modelId: string; circuitState: string }>(modelsApi + '/' + encodeURIComponent(id) + '/reset-circuit', 'POST');
export const getModelRouting = () => request<RoutingRuleView[]>(modelsApi + '/routing');
export const saveModelRouting = (rules: RoutingRuleInput[]) => request<RoutingRuleView[]>(modelsApi + '/routing', 'PUT', rules);
export const getModelObservability = (limit = 30) => request<ObservabilityReport>(modelsApi + '/observability?limit=' + limit);

export async function streamMessage(
  id: number, requestId: string, text: string, signal: AbortSignal, onEvent: (event: StreamEvent) => void,
  knowledgeId?: number, mode?: ExecutionMode,
) {
  return stream(chat + '/' + id + '/messages', { requestId, text, knowledgeId, mode }, signal, onEvent);
}

export async function resumeAgent(
  id: number, agentId: string, requestId: string, signal: AbortSignal, onEvent: (event: StreamEvent) => void,
) {
  return stream(chat + '/' + id + '/agents/' + agentId + '/resume', { requestId }, signal, onEvent);
}

async function stream(path: string, payload: object, signal: AbortSignal, onEvent: (event: StreamEvent) => void) {
  const response = await fetch(path, {
    method: 'POST', signal, body: JSON.stringify(payload),
    headers: { 'Content-Type': 'application/json', Accept: 'text/event-stream, application/json' },
  });
  if (!response.ok) throw await responseError(response);
  if (!response.body || !response.headers.get('content-type')?.includes('text/event-stream')) {
    throw new Error('服务端没有返回流式响应');
  }
  const reader = response.body.pipeThrough(new TextDecoderStream()).getReader();
  let pending = '';
  let done = false;
  try {
    for (;;) {
      const frame = await reader.read();
      if (frame.done) break;
      pending += frame.value;
      const records = pending.split(/\r?\n\r?\n/);
      pending = records.pop() ?? '';
      for (const record of records) {
        const name = record.match(/^event: *(.*)$/m)?.[1].trim();
        const data = record.split(/\r?\n/).filter(line => line.startsWith('data:'))
          .map(line => line.slice(5).replace(/^ /, '')).join('\n');
        if (!name || !data) continue;
        const body = JSON.parse(data);
        if (name === 'tool') onEvent({ type: 'tool', call: body });
        if (name === 'agent') onEvent({ type: 'agent', trace: body });
        if (name === 'context') onEvent({ type: 'context', trace: body });
        if (name === 'sources') onEvent({ type: 'sources', trace: body });
        if (name === 'start' || name === 'delta' || name === 'error' || name === 'done') {
          onEvent({ ...body, type: name } as StreamEvent);
        }
        if (name === 'done') done = true;
      }
    }
  } finally {
    await reader.cancel().catch(() => {});
    reader.releaseLock();
  }
  if (!done && !signal.aborted) throw new Error('流式连接已中断，已保存的回复可在会话中查看');
}
