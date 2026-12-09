import { request } from './ai';

export interface Strategy {
  vector: boolean; keyword: boolean; rrf: boolean; rerank: boolean; rewrite: boolean;
  candidates: number; topK: number; rrfK: number; minSimilarity: number;
}
export interface KnowledgeInput {
  name: string; description: string; chunkSize: number; chunkOverlap: number; strategy: Strategy;
}
export interface KnowledgeBase extends KnowledgeInput { id: number; documentCount: number; createdAt: string }
export interface KnowledgeDocument {
  id: number; knowledgeId: number; name: string; format: string; fileSize: number;
  state: 'QUEUED' | 'PROCESSING' | 'READY' | 'FAILED';
  progress: number; stage: string; error: string | null;
  vectorState: 'PENDING' | 'READY' | 'UNCONFIGURED' | 'FAILED';
  chunkCount: number; createdAt: string; updatedAt: string;
}
export interface Chunk {
  id: number; documentId: number; ordinal: number; page: number | null; heading: string;
  startOffset: number; endOffset: number; text: string; vectorIndexed: boolean;
}
export interface RagSource extends Omit<Chunk, 'id' | 'vectorIndexed'> {
  reference: string; chunkId: number; documentName: string;
  vectorScore: number | null; keywordScore: number | null; rankScore: number; rerankScore: number | null;
}
export interface RetrievalTrace {
  knowledgeId: number; query: string; elapsedMs: number; ranking: string;
  stages: Record<string, number>; warnings: string[]; sources: RagSource[];
}
export type RagModelKind = 'embedding' | 'rerank';
export interface RagModelForm {
  baseUrl: string; model: string; apiKey?: string;
  dimensions?: number; batchSize?: number; rebuild?: boolean;
}
export interface RagModelView extends Omit<RagModelForm, 'apiKey' | 'rebuild'> {
  keyConfigured: boolean; keyStorageEnabled: boolean; configured: boolean; hasDocuments: boolean; revision: number;
}

export const defaultKnowledge: KnowledgeInput = {
  name: '', description: '', chunkSize: 800, chunkOverlap: 120,
  strategy: { vector: true, keyword: true, rrf: true, rerank: false, rewrite: false,
    candidates: 16, topK: 5, rrfK: 60, minSimilarity: 0.32 },
};
const path = '/api/knowledge';
const documents = (id: number) => path + '/' + id + '/documents';
const document = (id: number, doc: number) => documents(id) + '/' + doc;
const model = (kind: RagModelKind) => '/api/ai/rag-model/' + kind;
export const listKnowledge = () => request<KnowledgeBase[]>(path);
export const createKnowledge = (input: KnowledgeInput) => request<KnowledgeBase>(path, 'POST', input);
export const updateKnowledge = (id: number, input: KnowledgeInput) => request<KnowledgeBase>(path + '/' + id, 'PUT', input);
export const deleteKnowledge = (id: number) => request<void>(path + '/' + id, 'DELETE');
export const listDocuments = (id: number) => request<KnowledgeDocument[]>(documents(id));
export const getDocument = (id: number, doc: number) => request<KnowledgeDocument>(document(id, doc));
export const uploadDocument = (id: number, file: File) => {
  const data = new FormData();
  data.append('file', file);
  return request<KnowledgeDocument>(documents(id), 'POST', data);
};
export const removeDocument = (id: number, doc: number) => request<void>(document(id, doc), 'DELETE');
export const reindexDocument = (id: number, doc: number) => request<KnowledgeDocument>(document(id, doc) + '/reindex', 'POST');
export const getChunks = (id: number, doc: number, offset = 0, limit = 30) =>
  request<Chunk[]>(document(id, doc) + '/chunks?offset=' + offset + '&limit=' + limit);
export const searchKnowledge = (id: number, query: string) =>
  request<RetrievalTrace>(path + '/' + id + '/search', 'POST', { query }, 80000);
export const getRagModel = (kind: RagModelKind) => request<RagModelView>(model(kind));
export const saveRagModel = (kind: RagModelKind, values: RagModelForm) => request<RagModelView>(model(kind), 'PUT', values);
export const testRagModel = (kind: RagModelKind) =>
  request<{ connected: boolean; dimensions?: number }>(model(kind) + '/test', 'POST');
