import axios from 'axios';

interface ApiResponse<T> { success: boolean; message: string; data: T }
export type Status = 'PENDING' | 'IN_PROGRESS' | 'RESOLVED' | 'CLOSED';
export type Priority = 'LOW' | 'NORMAL' | 'HIGH';
export interface Ticket {
  id: number; title: string; description: string; priority: Priority; status: Status;
  createdAt: string; updatedAt: string;
}
export interface TicketRecord {
  id: number; previousStatus: Status | null; newStatus: Status; createdAt: string;
}
export interface TicketView { ticket: Ticket; records: TicketRecord[] }
export type NewTicket = Pick<Ticket, 'title' | 'description' | 'priority'>;
export type Readiness = { postgres: boolean; pgvector: boolean; redis: boolean };

const api = axios.create({ baseURL: '/api', timeout: 10000 });
export const listTickets = async () => (await api.get<ApiResponse<Ticket[]>>('/tickets')).data.data;
export const getTicket = async (id: string) => (await api.get<ApiResponse<TicketView>>('/tickets/' + id)).data.data;
export const createTicket = async (ticket: NewTicket) => (await api.post<ApiResponse<Ticket>>('/tickets', ticket)).data.data;
export const updateStatus = async (id: string, status: Status) => (
  await api.patch<ApiResponse<Ticket>>('/tickets/' + id + '/status', { status })
).data.data;
export async function getReadiness() {
  const { data } = await api.get<ApiResponse<Readiness>>('/health/readiness', { validateStatus: code => code === 200 || code === 503 });
  if (!data.data || typeof data.data.postgres !== 'boolean') throw new Error('状态接口暂不可用');
  return data.data;
}
export function errorMessage(error: unknown) {
  if (axios.isAxiosError<ApiResponse<unknown>>(error)) {
    return error.response?.data?.message || '无法连接后端，请检查服务状态。';
  }
  return error instanceof Error ? error.message : '请求失败，请重试。';
}
