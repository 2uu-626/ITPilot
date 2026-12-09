import type { ContextTrace } from '../services/ai';

const strategyNames: Record<string, string> = {
  RAW_HISTORY: '原文基线', SLIDING_WINDOW: '滑动窗口', WINDOW_WITH_MEMORY: '窗口＋记忆',
};
const sourceNames: Record<string, string> = {
  RECENT: '近期消息', SUMMARY: '历史摘要', VECTOR_RECALL: '向量召回',
  TOOL_CHECKPOINT: '工具检查点', APPROVAL_CHECKPOINT: '审批检查点',
};
const recallLabels: Record<string, string> = {
  MATCHED: '已召回当前会话记忆', NO_MATCH: '没有匹配的长期记忆',
  NO_QUERY_OR_ARCHIVE: '暂无可召回的历史摘要', LOCAL_DEMO_ONLY: '长期记忆仅限本地演示',
  FALLBACK_TO_SUMMARY: '向量服务暂不可用，已使用摘要', CANCELLED: '召回已取消',
};

export default function ContextUsage({ trace }: { trace: ContextTrace }) {
  const recent = trace.inputs.at(-1);
  const baseline = trace.strategies.find(strategy => strategy.name === 'RAW_HISTORY');
  const blended = trace.strategies.find(strategy => strategy.name === 'WINDOW_WITH_MEMORY');
  const saved = baseline && blended && baseline.historyTokens > 0 && blended.historyTokens < baseline.historyTokens
    ? Math.round(100 * (baseline.historyTokens - blended.historyTokens) / baseline.historyTokens) : null;
  return <details className="chat-tool chat-context" aria-label="上下文用量">
    <summary>
      上下文 {recent ? recent.estimatedInput.toLocaleString() + ' / ' + trace.inputBudget.toLocaleString() + '估算Token'
        : '未发送模型请求'}{saved != null && <span className="chat-context-saving">历史减少{saved}%</span>}
    </summary>
    <div className="chat-context-body">
      <p>模型窗口 {trace.modelWindow.toLocaleString()} · 输出预留 {trace.outputReserve.toLocaleString()}Token</p>
      {recent && <p>工具定义估算 {recent.toolSchemaTokens}Token · 预算裁剪 {recent.omittedMessages}条
        {recent.providerPromptTokens != null ? ' · 最近请求实际输入 ' + recent.providerPromptTokens + 'Token' : ''}</p>}
      {trace.rawToolTokens > 0 && <p>工具观察估算 {trace.rawToolTokens} → {trace.keptToolTokens}Token</p>}
      {trace.strategies.length > 0 && <table>
        <thead><tr><th>历史策略</th><th>估算Token</th><th>原文／覆盖消息</th></tr></thead>
        <tbody>{trace.strategies.map(item => <tr key={item.name}>
          <td>{strategyNames[item.name]}</td><td>{item.historyTokens.toLocaleString()}</td>
          <td>{item.rawMessages}／{item.coveredMessages}</td>
        </tr>)}</tbody>
      </table>}
      {(trace.mode === 'AGENT' || trace.mode === 'MULTI_AGENT' || trace.mode === 'FIXED_WORKFLOW') && <p>{recallLabels[trace.recall]}</p>}
      {trace.sources.length > 0 && <ul>{trace.sources.map((source, index) => <li
        key={source.kind + '-' + (source.toolCallId ?? source.lastMessageId ?? index)}>
        {sourceNames[source.kind]}
        {source.firstMessageId != null && <> · <a href={'#message-' + source.firstMessageId}>#{source.firstMessageId}</a>
          {source.lastMessageId !== source.firstMessageId && <>–<a href={'#message-' + source.lastMessageId}>#{source.lastMessageId}</a></>}</>}
        {source.score != null && <> · 相似度 {Math.round(source.score * 100)}%</>}
      </li>)}</ul>}
    </div>
  </details>;
}
