import assert from 'node:assert/strict';

const base = process.argv[2] || 'http://127.0.0.1:5173';
async function request(path, status, method = 'GET', payload) {
  const response = await fetch(new URL(path, base), {
    method,
    headers: payload ? { 'Content-Type': 'application/json' } : {},
    body: payload ? JSON.stringify(payload) : undefined,
    signal: AbortSignal.timeout(10000),
  });
  const result = await response.json();
  assert.equal(response.status, status, JSON.stringify(result));
  return result;
}

const readiness = await request('/api/health/readiness', 200);
assert.deepEqual(readiness.data, { postgres: true, pgvector: true, redis: true });
console.log('PASS PostgreSQL, pgvector, Redis via the frontend proxy');

const path = '/api/tickets';
const invalid = await request(path, 400, 'POST', { title: '', description: 'test', priority: 'NORMAL' });
assert.equal(invalid.success, false);
const title = 'ITPilot smoke test ' + new Date().toISOString();
const created = await request(path, 201, 'POST', { title, description: 'Local endpoint verification', priority: 'HIGH' });
assert.equal(created.data.status, 'PENDING');
const id = created.data.id;
const detailPath = path + '/' + id;
assert.equal((await request(detailPath, 200)).data.ticket.title, title);
assert.ok((await request(path, 200)).data.some(ticket => ticket.id === id));
await request(detailPath + '/status', 409, 'PATCH', { status: 'RESOLVED' });
await request(detailPath + '/status', 200, 'PATCH', { status: 'IN_PROGRESS' });
await request(detailPath + '/status', 200, 'PATCH', { status: 'IN_PROGRESS' });
const updated = await request(detailPath, 200);
assert.equal(updated.data.ticket.status, 'IN_PROGRESS');
assert.deepEqual(updated.data.records.map(record => record.newStatus), ['PENDING', 'IN_PROGRESS']);
console.log('PASS create, detail, list, status transition, audit history, validation, conflict, repeated update. Ticket ID:', id);
