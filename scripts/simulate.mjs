#!/usr/bin/env node
/**
 * Tomato Live — G2 Stress & Movement Simulator
 * Zero external dependencies (requires Node.js 18+/22+).
 *
 * Usage:
 *   node scripts/simulate.mjs --url http://localhost:8080 --riders 100 --orders 200 --duration 90
 *   node scripts/simulate.mjs --url http://localhost:8080 --riders 100 --orders 300 --duration 120
 */
import crypto from "node:crypto";

const args = parseArgs(process.argv.slice(2));
const BASE_URL = (args.url || process.env.BASE_URL || "http://localhost:8080").replace(/\/$/, "");
const NUM_RIDERS = Number(args.riders || 100);
const NUM_ORDERS = Number(args.orders || 200);
const NUM_RESTAURANTS = Number(args.restaurants || 15);
const NUM_CUSTOMERS = Number(args.customers || 50);
const RIDER_CAPACITY = Number(args.capacity || 2);
const WEBHOOK_SECRET = args.secret || process.env.PAYMENT_WEBHOOK_SECRET || "whsec_aiopen_r2_test";
const DURATION_SEC = Number(args.duration || 90);

const CITY_CENTER = { lat: 12.9716, lng: 77.5946 };

const metrics = {
  ordersCreated: 0,
  ordersReady: 0,
  offersAccepted: 0,
  ordersPickedUp: 0,
  ordersDelivered: 0,
  locationPings: 0,
  sseEventsReceived: 0,
  doubleAssignments: 0,
  capacityViolations: 0,
  errors: 0,
  dispatchLatenciesMs: [],
};

const orderAssignedRider = new Map(); // orderId -> riderId (assert zero double assignment!)
const riderActiveOrders = new Map();  // riderId -> Set(orderId) (assert zero capacity violation!)
const orderReadyAt = new Map();       // orderId -> timestamp ms
const orderMeta = new Map();          // orderId -> { pickup, dropoff, customerToken }

async function api(path, { method = "GET", token, headers = {}, body } = {}) {
  const reqHeaders = { ...headers };
  if (token) reqHeaders["Authorization"] = `Bearer ${token}`;
  if (body !== undefined && typeof body !== "string") {
    reqHeaders["Content-Type"] = "application/json";
    body = JSON.stringify(body);
  }
  const res = await fetch(`${BASE_URL}${path}`, { method, headers: reqHeaders, body });
  const text = await res.text();
  let json = null;
  try { json = text ? JSON.parse(text) : null; } catch {}
  return { status: res.status, ok: res.ok, json, text };
}

function signWebhook(rawBody) {
  const ts = Math.floor(Date.now() / 1000);
  const sig = crypto
    .createHmac("sha256", WEBHOOK_SECRET)
    .update(`${ts}.${rawBody}`)
    .digest("hex");
  return `t=${ts},v1=${sig}`;
}

async function subscribeSseSample(orderId, customerToken, abortSignal) {
  try {
    const res = await fetch(`${BASE_URL}/api/orders/${orderId}/track`, {
      headers: { Authorization: `Bearer ${customerToken}`, Accept: "text/event-stream" },
      signal: abortSignal,
    });
    if (!res.ok || !res.body) return;
    const reader = res.body.getReader();
    const decoder = new TextDecoder();
    while (true) {
      const { value, done } = await reader.read();
      if (done) break;
      const chunk = decoder.decode(value, { stream: true });
      const lines = chunk.split("\n").filter((l) => l.startsWith("data:"));
      metrics.sseEventsReceived += lines.length;
    }
  } catch {
    // Aborted cleanly on simulation end
  }
}

async function main() {
  console.log(`\n🍅 Tomato Live Simulator starting against ${BASE_URL}`);
  console.log(`   Riders=${NUM_RIDERS} (capacity=${RIDER_CAPACITY}), Orders=${NUM_ORDERS}, Restaurants=${NUM_RESTAURANTS}, Duration=${DURATION_SEC}s\n`);

  // 1. Create actors via eval hook
  const actorsRes = await api("/api/eval/actors", {
    method: "POST",
    body: {
      riders: NUM_RIDERS,
      restaurants: NUM_RESTAURANTS,
      customers: NUM_CUSTOMERS,
      near: CITY_CENTER,
      rider_capacity: RIDER_CAPACITY,
    },
  });
  if (!actorsRes.ok) {
    throw new Error(`Failed to create eval actors (${actorsRes.status}): ${actorsRes.text}`);
  }
  const { riders, restaurants, customers } = actorsRes.json;
  console.log(`✅ Created ${riders.length} riders, ${restaurants.length} restaurants, ${customers.length} customers`);

  // Initialize rider positions & state
  const riderState = riders.map((r) => {
    riderActiveOrders.set(r.id, new Set());
    return {
      ...r,
      lat: CITY_CENTER.lat + (Math.random() - 0.5) * 0.015,
      lng: CITY_CENTER.lng + (Math.random() - 0.5) * 0.015,
      assignedQueue: [], // [{ orderId, phase: 'TO_PICKUP' | 'TO_DROPOFF', ticks: 0 }]
    };
  });

  const sseController = new AbortController();
  const ssePromises = [];

  // 2. Start 5-second rider movement & offer-polling loop
  let running = true;
  const riderLoop = (async () => {
    while (running) {
      const loopStart = Date.now();
      await Promise.all(
        riderState.map(async (r) => {
          // Move rider slightly toward active target (or drift around city center)
          let targetLat = CITY_CENTER.lat + (Math.random() - 0.5) * 0.01;
          let targetLng = CITY_CENTER.lng + (Math.random() - 0.5) * 0.01;
          if (r.assignedQueue.length > 0) {
            const active = r.assignedQueue[0];
            const meta = orderMeta.get(active.orderId);
            if (meta) {
              const target = active.phase === "TO_PICKUP" ? meta.pickup : meta.dropoff;
              targetLat = target.lat;
              targetLng = target.lng;
            }
          }
          r.lat += (targetLat - r.lat) * 0.45;
          r.lng += (targetLng - r.lng) * 0.45;

          const ping = await api(`/api/riders/${r.id}/location`, {
            method: "POST",
            token: r.token,
            body: { lat: r.lat, lng: r.lng, speed_kmh: 26.0 },
          });
          if (ping.ok) metrics.locationPings++;

          // Poll offers if rider has free capacity
          const offersRes = await api(`/api/riders/${r.id}/offers`, { token: r.token });
          if (offersRes.ok && offersRes.json?.offers?.length) {
            for (const offer of offersRes.json.offers) {
              const acc = await api(`/api/riders/${r.id}/offers/${offer.offer_id}/accept`, {
                method: "POST",
                token: r.token,
              });
              if (acc.ok) {
                metrics.offersAccepted++;
                const orderId = offer.order_id;
                if (orderAssignedRider.has(orderId) && orderAssignedRider.get(orderId) !== r.id) {
                  metrics.doubleAssignments++;
                  console.error(`❌ DOUBLE ASSIGNMENT DETECTED on order ${orderId}!`);
                }
                orderAssignedRider.set(orderId, r.id);

                const activeSet = riderActiveOrders.get(r.id);
                activeSet.add(orderId);
                if (activeSet.size > r.capacity) {
                  metrics.capacityViolations++;
                  console.error(`❌ CAPACITY VIOLATION on rider ${r.id}: ${activeSet.size}/${r.capacity}`);
                }

                if (orderReadyAt.has(orderId)) {
                  metrics.dispatchLatenciesMs.push(Date.now() - orderReadyAt.get(orderId));
                }
                r.assignedQueue.push({ orderId, phase: "TO_PICKUP", ticks: 0 });
              }
            }
          }

          // Advance active deliveries realistically (1 tick to pickup, 1-2 ticks to deliver)
          const remaining = [];
          for (const task of r.assignedQueue) {
            task.ticks++;
            if (task.phase === "TO_PICKUP" && task.ticks >= 1) {
              const pu = await api(`/api/orders/${task.orderId}/status`, {
                method: "POST",
                token: r.token,
                body: { status: "PICKED_UP" },
              });
              if (pu.ok) {
                metrics.ordersPickedUp++;
                task.phase = "TO_DROPOFF";
                task.ticks = 0;
              }
              remaining.push(task);
            } else if (task.phase === "TO_DROPOFF" && task.ticks >= 2) {
              const del = await api(`/api/orders/${task.orderId}/status`, {
                method: "POST",
                token: r.token,
                body: { status: "DELIVERED" },
              });
              if (del.ok) {
                metrics.ordersDelivered++;
                riderActiveOrders.get(r.id).delete(task.orderId);
              } else {
                remaining.push(task);
              }
            } else {
              remaining.push(task);
            }
          }
          r.assignedQueue = remaining;
        })
      );

      const elapsed = Date.now() - loopStart;
      await sleep(Math.max(400, 5000 - elapsed));
    }
  })();

  // 3. Stream NUM_ORDERS orders over ~60% of DURATION_SEC so deliveries can finish inside window
  const spawnWindowMs = Math.max(10_000, DURATION_SEC * 550);
  const intervalMs = spawnWindowMs / NUM_ORDERS;

  for (let i = 0; i < NUM_ORDERS; i++) {
    const customer = customers[i % customers.length];
    const restaurant = restaurants[i % restaurants.length];
    const dropoff = {
      lat: CITY_CENTER.lat + (Math.random() - 0.5) * 0.02,
      lng: CITY_CENTER.lng + (Math.random() - 0.5) * 0.02,
    };

    (async () => {
      try {
        const createRes = await api("/api/orders", {
          method: "POST",
          token: customer.token,
          headers: { "Idempotency-Key": `sim-${Date.now()}-${i}` },
          body: {
            restaurant_id: restaurant.id,
            items: [{ name: "Biryani Bowl", quantity: 1, price: 299.0 }],
            dropoff,
          },
        });
        if (!createRes.ok) {
          metrics.errors++;
          return;
        }
        metrics.ordersCreated++;
        const order = createRes.json;
        orderMeta.set(order.id, {
          pickup: order.pickup_location,
          dropoff: order.dropoff_location,
          customerToken: customer.token,
        });

        // Subscribe SSE on 10 sample orders to validate live tracking + ETA stream
        if (i < 10) {
          ssePromises.push(subscribeSseSample(order.id, customer.token, sseController.signal));
        }

        // Send signed payment.succeeded webhook
        const whBody = JSON.stringify({
          id: `evt_sim_${order.id}`,
          type: "payment.succeeded",
          data: { order_id: order.id, amount: order.total },
        });
        const whRes = await api("/api/payments/webhook", {
          method: "POST",
          headers: { "Content-Type": "application/json", "X-Signature": signWebhook(whBody) },
          body: whBody,
        });
        if (!whRes.ok) {
          metrics.errors++;
          return;
        }

        // Mark order READY -> triggers async dispatch worker
        orderReadyAt.set(order.id, Date.now());
        const readyRes = await api(`/api/orders/${order.id}/status`, {
          method: "POST",
          token: restaurant.token,
          body: { status: "READY" },
        });
        if (readyRes.ok) metrics.ordersReady++;
        else metrics.errors++;
      } catch {
        metrics.errors++;
      }
    })();

    if ((i + 1) % 50 === 0) {
      console.log(`   ...dispatched ${i + 1}/${NUM_ORDERS} orders (accepted=${metrics.offersAccepted}, delivered=${metrics.ordersDelivered})`);
    }
    await sleep(intervalMs);
  }

  // Wait for remaining deliveries up to end of DURATION_SEC
  const finishDeadline = Date.now() + Math.max(15_000, DURATION_SEC * 450);
  while (Date.now() < finishDeadline && metrics.ordersDelivered < metrics.ordersReady) {
    await sleep(1000);
  }

  running = false;
  sseController.abort();
  await Promise.race([riderLoop, sleep(6000)]);
  await Promise.allSettled(ssePromises);

  // Summary report
  const sortedLat = [...metrics.dispatchLatenciesMs].sort((a, b) => a - b);
  const p50 = sortedLat.length ? sortedLat[Math.floor(sortedLat.length * 0.5)] : 0;
  const p95 = sortedLat.length ? sortedLat[Math.floor(sortedLat.length * 0.95)] : 0;

  console.log("\n================ SIMULATION REPORT ================");
  console.log(`Orders Created:       ${metrics.ordersCreated}/${NUM_ORDERS}`);
  console.log(`Orders READY:         ${metrics.ordersReady}`);
  console.log(`Offers Accepted:      ${metrics.offersAccepted}`);
  console.log(`Orders Picked Up:     ${metrics.ordersPickedUp}`);
  console.log(`Orders Delivered:     ${metrics.ordersDelivered}`);
  console.log(`Location Pings Sent:  ${metrics.locationPings}`);
  console.log(`SSE Events Received:  ${metrics.sseEventsReceived}`);
  console.log(`Dispatch Latency p50: ${p50} ms | p95: ${p95} ms`);
  console.log(`Double Assignments:   ${metrics.doubleAssignments}`);
  console.log(`Capacity Violations:  ${metrics.capacityViolations}`);
  console.log(`HTTP Errors:          ${metrics.errors}`);
  console.log("===================================================\n");

  if (metrics.doubleAssignments > 0 || metrics.capacityViolations > 0) {
    process.exit(1);
  }
}

function sleep(ms) {
  return new Promise((r) => setTimeout(r, ms));
}

function parseArgs(argv) {
  const out = {};
  for (let i = 0; i < argv.length; i++) {
    if (argv[i].startsWith("--")) {
      out[argv[i].slice(2)] = argv[i + 1];
      i++;
    }
  }
  return out;
}

main().catch((err) => {
  console.error("Simulator failed:", err);
  process.exit(1);
});
