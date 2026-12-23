import crypto from 'node:crypto';

const BASE_URL = process.env.API_BASE_URL || 'http://localhost:8080';
const WEBHOOK_SECRET = process.env.PAYMENT_WEBHOOK_SECRET || 'whsec_aiopen_r2_test';
const NUM_RIDERS = Number(process.env.NUM_RIDERS || 100);
const NUM_ORDERS = Number(process.env.NUM_ORDERS || 300);
const RIDER_CAPACITY = Number(process.env.RIDER_CAPACITY || 2);

async function req(path, options = {}, token) {
  const headers = { 'Content-Type': 'application/json', ...(options.headers || {}) };
  if (token) headers['Authorization'] = `Bearer ${token}`;
  const res = await fetch(`${BASE_URL}${path}`, { ...options, headers });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) throw new Error(`${path} -> ${res.status}: ${JSON.stringify(data)}`);
  return data;
}

function signWebhook(orderId, amount) {
  const payload = JSON.stringify({
    id: `sim_evt_${crypto.randomUUID()}`,
    type: 'payment.succeeded',
    data: { order_id: orderId, amount },
  });
  const ts = Math.floor(Date.now() / 1000).toString();
  const v1 = crypto.createHmac('sha256', WEBHOOK_SECRET).update(`${ts}.${payload}`).digest('hex');
  return { payload, sig: `t=${ts},v1=${v1}` };
}

async function main() {
  const startMs = Date.now();
  console.log(`Bootstrapping ${NUM_RIDERS} riders (capacity=${RIDER_CAPACITY}), 10 restaurants, 50 customers at ${BASE_URL}...`);
  const actors = await req('/api/eval/actors', {
    method: 'POST',
    body: JSON.stringify({
      riders: NUM_RIDERS,
      restaurants: 10,
      customers: 50,
      near: { lat: 12.9716, lng: 77.5946 },
      rider_capacity: RIDER_CAPACITY,
    }),
  });

  // Start 5s moving rider pings
  const pingInterval = setInterval(async () => {
    await Promise.allSettled(
      actors.riders.map((r, i) =>
        req(
          `/api/riders/${r.id}/location`,
          {
            method: 'POST',
            body: JSON.stringify({
              lat: 12.9716 + ((i % 10) - 5) * 0.002 + (Math.random() - 0.5) * 0.001,
              lng: 77.5946 + (Math.floor(i / 10) - 5) * 0.002 + (Math.random() - 0.5) * 0.001,
            }),
          },
          r.token
        )
      )
    );
  }, 5000);

  console.log(`Creating, paying, and marking READY ${NUM_ORDERS} orders...`);
  const batchSize = 25;
  for (let start = 0; start < NUM_ORDERS; start += batchSize) {
    const chunk = Array.from({ length: Math.min(batchSize, NUM_ORDERS - start) }, (_, j) => start + j);
    await Promise.all(
      chunk.map(async (i) => {
        const cust = actors.customers[i % actors.customers.length];
        const rest = actors.restaurants[i % actors.restaurants.length];
        const order = await req(
          '/api/orders',
          {
            method: 'POST',
            headers: { 'Idempotency-Key': `sim-order-${Date.now()}-${i}` },
            body: JSON.stringify({ restaurantId: rest.id, total: 350 + (i % 5) * 50 }),
          },
          cust.token
        );
        const { payload, sig } = signWebhook(order.id, order.total);
        const whRes = await fetch(`${BASE_URL}/api/payments/webhook`, {
          method: 'POST',
          headers: { 'Content-Type': 'application/json', 'X-Signature': sig },
          body: payload,
        });
        if (!whRes.ok) throw new Error(`Webhook failed for ${order.id}: ${whRes.status}`);
        await req(`/api/orders/${order.id}/status`, { method: 'POST', body: JSON.stringify({ status: 'READY' }) }, rest.token);
      })
    );
  }

  console.log('Polling rider offers, accepting, and completing deliveries to release capacity...');
  const assignedOrders = new Set();
  const riderActiveCount = new Map(actors.riders.map((r) => [r.id, 0]));
  let doubleAssignments = 0;
  let capacityViolations = 0;
  let deliveredCount = 0;

  for (let round = 0; round < 60; round++) {
    await new Promise((r) => setTimeout(r, 1500));
    await Promise.allSettled(
      actors.riders.map(async (r) => {
        const { offers } = await req(`/api/riders/${r.id}/offers`, {}, r.token);
        for (const o of offers) {
          let accepted = false;
          try {
            await req(`/api/riders/${r.id}/offers/${o.offer_id}/accept`, { method: 'POST' }, r.token);
            accepted = true;
          } catch {
            // expected if capacity full or offer expired
          }
          if (!accepted) continue;

          if (assignedOrders.has(o.order_id)) doubleAssignments++;
          assignedOrders.add(o.order_id);

          const nextLoad = (riderActiveCount.get(r.id) || 0) + 1;
          if (nextLoad > RIDER_CAPACITY) capacityViolations++;
          riderActiveCount.set(r.id, nextLoad);

          // Simulate pickup & delivery (with 1 retry on transient network error)
          for (let attempt = 0; attempt < 2; attempt++) {
            try {
              await req(`/api/orders/${o.order_id}/status`, { method: 'POST', body: JSON.stringify({ status: 'PICKED_UP' }) }, r.token);
              await req(`/api/orders/${o.order_id}/status`, { method: 'POST', body: JSON.stringify({ status: 'DELIVERED' }) }, r.token);
              riderActiveCount.set(r.id, Math.max(0, (riderActiveCount.get(r.id) || 1) - 1));
              deliveredCount++;
              break;
            } catch {
              await new Promise((res) => setTimeout(res, 200));
            }
          }
        }
      })
    );
    if (assignedOrders.size >= NUM_ORDERS) break;
  }

  clearInterval(pingInterval);
  const elapsedSeconds = Math.round((Date.now() - startMs) / 100) / 10;
  console.log(
    `Simulation complete in ${elapsedSeconds}s: assigned=${assignedOrders.size}/${NUM_ORDERS}, delivered=${deliveredCount}/${NUM_ORDERS}, ` +
    `doubleAssignments=${doubleAssignments}, capacityViolations=${capacityViolations}`
  );

  if (doubleAssignments > 0 || capacityViolations > 0 || assignedOrders.size < NUM_ORDERS || deliveredCount < NUM_ORDERS) {
    console.error('Simulation FAILED assertions!');
    process.exit(1);
  }
  console.log('Simulation PASSED all assertions!');
}

main().catch((err) => {
  console.error(err);
  process.exit(1);
});
