import assert from 'node:assert/strict';

const base = process.argv[2] || 'http://127.0.0.1:18573';
const request = (path) => fetch(new URL(path, base), { signal: AbortSignal.timeout(15000) });

const page = await request('/');
assert.equal(page.status, 200);
assert.match(page.headers.get('content-type') || '', /^text\/html\b/);
const html = await page.text();
const asset = html.match(/<script\b[^>]*\bsrc="(\/assets\/[^"]+\.js)"/)?.[1];
assert.ok(asset, 'The built React entry script was not found');
const staticResponse = await request(asset);
assert.equal(staticResponse.status, 200);
assert.match(staticResponse.headers.get('content-type') || '', /javascript/);
await staticResponse.arrayBuffer();
const deepLink = await request('/tickets/1');
assert.equal(deepLink.status, 200);
assert.equal(await deepLink.text(), html);
console.log('PASS React index, JavaScript asset and SPA history fallback');

const health = await request('/api/health');
assert.equal(health.status, 200);
assert.deepEqual(await health.json(), { status: 'UP' });
const readiness = await request('/api/health/readiness');
assert.equal(readiness.status, 200);
assert.deepEqual((await readiness.json()).data, { postgres: true, pgvector: true, redis: true });
console.log('PASS API proxy, PostgreSQL, pgvector and Redis');

const stream = await request('/api/health/sse');
assert.equal(stream.status, 200);
assert.match(stream.headers.get('content-type') || '', /^text\/event-stream\b/);
const events = [];
let pending = '';
for await (const chunk of stream.body.pipeThrough(new TextDecoderStream())) {
  pending += chunk;
  const frames = pending.split(/\r?\n\r?\n/);
  pending = frames.pop();
  for (const frame of frames) {
    const event = frame.match(/^event:[ \t]*(.+)$/m)?.[1];
    const data = frame.match(/^data:[ \t]*(.+)$/m)?.[1];
    if (event) events.push({ event, data, receivedAt: performance.now() });
  }
}
assert.deepEqual(events.map(({ event, data }) => [event, data]), [
  ['ready', 'ready'],
  ['complete', 'complete'],
]);
const separation = events[1].receivedAt - events[0].receivedAt;
assert.ok(separation >= 500, `SSE events arrived together (${Math.round(separation)} ms apart)`);
console.log(`PASS SSE events were delivered ${Math.round(separation)} ms apart`);
