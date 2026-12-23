const API_BASE =
  import.meta.env.VITE_API_BASE_URL ||
  (typeof window !== 'undefined' && window.location.hostname === 'localhost' ? 'http://localhost:8080' : '');

export interface EvalActors {
  riders: { id: string; token: string; capacity: number }[];
  restaurants: { id: string; token: string }[];
  customers: { id: string; token: string }[];
}

export interface OrderDto {
  id: string;
  status: string;
  total: number;
  paymentStatus: string;
  customerId: string;
  restaurantId: string;
  assignedRiderId: string | null;
  pickupLat: number;
  pickupLng: number;
  dropoffLat: number;
  dropoffLng: number;
  delayReason: string | null;
  surgeMultiplier: number;
  etaSeconds: number | null;
  placedAt: string;
}

export async function apiFetch<T>(path: string, options: RequestInit = {}, token?: string): Promise<T> {
  const headers: Record<string, string> = {
    'Content-Type': 'application/json',
    ...(options.headers as Record<string, string> | undefined),
  };
  if (token) {
    headers['Authorization'] = `Bearer ${token}`;
  }
  const res = await fetch(`${API_BASE}${path}`, { ...options, headers });
  const data = await res.json().catch(() => ({}));
  if (!res.ok) {
    throw new Error(data?.error?.message || `HTTP ${res.status}`);
  }
  return data as T;
}

export async function signWebhookAndSend(orderId: string, amount: number): Promise<unknown> {
  const secret = 'whsec_aiopen_r2_test';
  const payload = JSON.stringify({
    id: `evt_${crypto.randomUUID()}`,
    type: 'payment.succeeded',
    data: { order_id: orderId, amount },
  });
  const ts = Math.floor(Date.now() / 1000).toString();
  const encoder = new TextEncoder();
  const key = await crypto.subtle.importKey(
    'raw',
    encoder.encode(secret),
    { name: 'HMAC', hash: 'SHA-256' },
    false,
    ['sign']
  );
  const sigBuf = await crypto.subtle.sign('HMAC', key, encoder.encode(`${ts}.${payload}`));
  const v1 = Array.from(new Uint8Array(sigBuf))
    .map((b) => b.toString(16).padStart(2, '0'))
    .join('');

  const res = await fetch(`${API_BASE}/api/payments/webhook`, {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'X-Signature': `t=${ts},v1=${v1}`,
    },
    body: payload,
  });
  const data = await res.json();
  if (!res.ok) {
    throw new Error(data?.error?.message || `Webhook failed (${res.status})`);
  }
  return data;
}

export function subscribeOrderTrack(
  orderId: string,
  token: string,
  onEvent: (eventType: string, data: Record<string, unknown>) => void
): EventSource {
  const url = `${API_BASE}/api/orders/${orderId}/track?token=${encodeURIComponent(token)}`;
  const es = new EventSource(url);
  const handler = (type: string) => (ev: MessageEvent) => {
    try {
      onEvent(type, JSON.parse(ev.data));
    } catch {
      // ignore ping
    }
  };
  es.addEventListener('order_status', handler('order_status'));
  es.addEventListener('rider_location', handler('rider_location'));
  es.addEventListener('eta_update', handler('eta_update'));
  return es;
}
