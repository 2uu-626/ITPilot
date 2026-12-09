import { Tag } from 'antd';
import type { Priority, Status } from '../services/api';

export const statusLabel: Record<Status, string> = {
  PENDING: '待处理', IN_PROGRESS: '处理中', RESOLVED: '已解决', CLOSED: '已关闭',
};
export const priorityLabel: Record<Priority, string> = { LOW: '低', NORMAL: '普通', HIGH: '高' };
const statusColor: Record<Status, string> = {
  PENDING: 'gold', IN_PROGRESS: 'blue', RESOLVED: 'green', CLOSED: 'default',
};
export const transitions: Record<Status, Status[]> = {
  PENDING: ['IN_PROGRESS', 'CLOSED'],
  IN_PROGRESS: ['RESOLVED', 'CLOSED'],
  RESOLVED: ['IN_PROGRESS', 'CLOSED'],
  CLOSED: [],
};
export const ticketNumber = (id: number) => 'IT-' + String(id).padStart(5, '0');
export const dateLabel = (time: string) => new Date(time).toLocaleString('zh-CN', { hour12: false });
export function StatusTag({ status }: { status: Status }) {
  return <Tag bordered={false} color={statusColor[status]}>{statusLabel[status]}</Tag>;
}
