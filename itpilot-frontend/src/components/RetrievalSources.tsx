import { Alert, Space, Tag } from 'antd';
import type { RetrievalTrace } from '../services/knowledge';

const labels: Record<string, string> = {
  VECTOR: '向量', KEYWORD: '关键词', RRF: '混合 · RRF', HYBRID_SCORE: '混合 · 分数融合', NONE: '无结果',
};
const stages: Record<string, string> = { rewrite: '重写', vector: '向量', keyword: '关键词', fusion: '融合', rerank: '重排', context: '上下文' };
const score = (value: number | null) => value == null ? '—' : value.toFixed(4);

export default function RetrievalSources({ trace }: { trace: RetrievalTrace }) {
  const [ranking, rerank] = trace.ranking.split('+');
  return <section className="rag-sources" aria-label="检索来源">
    <Space wrap size={[8, 4]}>
      <strong>检索来源</strong><Tag>{labels[ranking] ?? ranking}{rerank ? ' · Rerank' : ''}</Tag>
      <span className="muted">{trace.elapsedMs} ms</span>
      <span className="muted">{Object.entries(trace.stages).map(([name, ms]) => (stages[name] ?? name) + ' ' + ms + ' ms').join(' · ')}</span>
    </Space>
    <p className="muted">检索词 {trace.query}</p>
    {trace.warnings.map(warning => <Alert key={warning} type="warning" title={warning} />)}
    {trace.sources.length === 0 && <p>没有匹配的文档片段。</p>}
    {trace.sources.map(source => <details className="rag-excerpt" key={source.chunkId}>
      <summary><Tag color="blue">{source.reference}</Tag>{source.documentName}
        {source.page != null ? ' · 第' + source.page + '页' : ''} · 片段{source.ordinal}
      </summary>
      {source.heading && <strong>{source.heading}</strong>}
      <p className="muted">位置 {source.startOffset}–{source.endOffset} · 余弦 {score(source.vectorScore)}
        {' · 关键词 ' + score(source.keywordScore)}{' · 排序 ' + score(source.rankScore)}
        {source.rerankScore == null ? '' : ' · Rerank ' + score(source.rerankScore)}</p>
      <pre>{source.text}</pre>
    </details>)}
  </section>;
}
